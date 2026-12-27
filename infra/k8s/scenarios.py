"""Bốn kịch bản về tiền trên cụm k3d: thay toàn bộ pod, triển khai một bản lỗi rồi quay lui, giết pod trước và sau khi
ngân hàng trừ tiền. Sau mỗi kịch bản, mỗi kỳ phí phải bị trừ tiền đúng một lần và không sự kiện nào bị mất (ADR-0021).

Mỗi lần chạy có một tiền tố `run` riêng trong mã tài khoản và số hợp đồng, nên chỉ đếm dữ liệu của chính nó. Outbox và
DLT thì đếm toàn hệ thống: một sự kiện kẹt lại là lỗi, dù của lần chạy nào.

Chạy: `make k8s-scenarios`, sau `make k8s-check`. Các pod trở lại như trước khi chạy; dữ liệu của mỗi lần chạy ở lại DB.
"""

import argparse
import contextlib
import json
import re
import sys
import threading
import time
import uuid
from collections import Counter
from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
from itertools import pairwise

import cluster
from cluster import NAMESPACE, NODE, ClusterError, kubectl
from deploy import register

PREMIUM = 500_000
OPENING = 5_000_000
PRODUCT = "HEALTH_K8S"
CUSTOMER = "CIF-K8S-0001"
MONEY_SERVICES = ("policy-service", "payment-service")
PAYMENT = "deployment/payment-service"
# Kafka client đổi dấu chấm trong tên topic thành gạch dưới
PREMIUM_LAG = r'^kafka_consumer_fetch_manager_records_lag\{.*topic="insurbank_policy_premium-due_v1"'
# Lệnh kết thúc ở UNKNOWN mà ngân hàng không nhận chỉ thu lại được khi hết hạn: 2 phút, cộng đối soát và lượt thu sau
SETTLE_S = 200
# Consumer tắt mà không rời nhóm thì Kafka chờ 45 giây (session.timeout.ms) mới giao partition cho pod khác. Lúc khỏe,
# khoảng lặng dài nhất đo được là 7 giây
STALL_S = 30
OUTBOXES = {"policy-db": "policy.outbox_event", "payment-db": "payment.outbox_event"}


@dataclass(frozen=True)
class Installment:
    id: str
    status: str
    last_payment: str | None  # payment mà Policy ghi nhận cho kỳ này
    succeeded: list[str]  # mọi payment SUCCEEDED của kỳ bên Payment


@dataclass(frozen=True)
class Account:
    ref: str
    balance: Decimal
    debits: int  # lệnh trừ tiền ngân hàng đã duyệt
    entries: int  # bút toán nợ trên sổ cái


@dataclass(frozen=True)
class Books:
    """Những gì hai DB và Kafka ghi lại sau một lần chạy."""

    installments: list[Installment]
    accounts: list[Account]
    unsent: dict[str, dict[str, int]]  # DB → trạng thái → số sự kiện chưa SENT
    dead_letters: dict[str, int]


def tally(counts: dict[str, int]) -> str:
    return ", ".join(f"{name}: {count}" for name, count in sorted(counts.items()))


def problems(books: Books, expected: int) -> list[str]:
    found = []
    statuses = Counter(i.status for i in books.installments)
    if statuses != {"PAID": expected}:
        found.append(f"mong {expected} kỳ PAID, có {tally(statuses) or 'không kỳ nào'}")
    for i in books.installments:
        if i.status == "PAID" and i.succeeded != [i.last_payment]:
            found.append(
                f"kỳ {i.id}: payment SUCCEEDED là {', '.join(i.succeeded) or 'không có'}, Policy ghi {i.last_payment}"
            )
    for a in books.accounts:
        if (a.debits, a.entries, a.balance) != (1, 1, OPENING - PREMIUM):
            found.append(
                f"tài khoản {a.ref}: {a.debits} lệnh trừ thành công, {a.entries} bút toán nợ, số dư {a.balance}; "
                f"mong 1, 1, {OPENING - PREMIUM}"
            )
    found += [f"outbox của {db}: {tally(counts)}" for db, counts in books.unsent.items() if counts]
    found += [f"{topic} có {count} message" for topic, count in books.dead_letters.items() if count]
    return found


def message_counts(offsets: str) -> dict[str, int]:
    """Cộng các partition trong kết quả của kafka-get-offsets, mỗi dòng `topic:partition:offset`."""
    counts: Counter[str] = Counter()
    for line in offsets.splitlines():
        topic, _, offset = line.split(":")
        counts[topic] += int(offset)
    return dict(counts)


def dead_letters() -> dict[str, int]:
    counts = message_counts(
        cluster.run(
            "docker", "exec", cluster.container("kafka"),
            "kafka-get-offsets", "--bootstrap-server", "kafka:29092", "--topic", r".*\.DLT",
        )
    )  # fmt: skip
    wanted = {f"{topic}.DLT" for topic in register.TOPICS}
    if missing := wanted - counts.keys():
        raise ClusterError(f"Không đọc được topic {', '.join(sorted(missing))}")
    return {topic: counts[topic] for topic in sorted(wanted)}


def unsent() -> dict[str, dict[str, int]]:
    return {
        db: {
            status: int(count)
            for status, count in cluster.psql(
                db, f"SELECT status, count(*) FROM {table} WHERE status <> 'SENT' GROUP BY 1;"
            )
        }
        for db, table in OUTBOXES.items()
    }


def read_books(run: str) -> Books:
    succeeded: dict[str, list[str]] = {}
    for schedule, payment in cluster.psql(
        "payment-db",
        f"""SELECT premium_schedule_id, id FROM payment.payment
        WHERE status = 'SUCCEEDED' AND debit_account_ref LIKE '{run}-%' ORDER BY id;""",
    ):
        succeeded.setdefault(schedule, []).append(payment)
    installments = cluster.psql(
        "policy-db",
        f"""SELECT s.id, s.status, s.last_payment_id FROM policy.premium_schedule s
        JOIN policy.policy p ON p.id = s.policy_id WHERE p.policy_number LIKE '{run}-%' ORDER BY s.id;""",
    )
    accounts = cluster.psql(
        "payment-db",
        f"""SELECT a.account_ref, a.balance,
            (SELECT count(*) FROM mock_core_bank.debit_request r WHERE r.account_id = a.id AND r.result = 'SUCCEEDED'),
            (SELECT count(*) FROM mock_core_bank.ledger_entry l WHERE l.account_id = a.id AND l.direction = 'D')
        FROM mock_core_bank.account a WHERE a.account_ref LIKE '{run}-%' ORDER BY a.account_ref;""",
    )
    return Books(
        installments=[Installment(i, status, last or None, succeeded.get(i, [])) for i, status, last in installments],
        accounts=[Account(ref, Decimal(b), int(debits), int(entries)) for ref, b, debits, entries in accounts],
        unsent=unsent(),
        dead_letters=dead_letters(),
    )


def violations(run: str, expected: int) -> list[str]:
    """Rỗng nghĩa là mỗi kỳ được trừ tiền đúng một lần và không sự kiện nào bị mất."""
    return problems(read_books(run), expected)


def open_accounts(run: str, count: int) -> list[str]:
    refs = [f"{run}-{uuid.uuid4().hex[:12]}" for _ in range(count)]
    rows = ", ".join(f"('{uuid.uuid4()}', '{CUSTOMER}', '{ref}', 'VND', {OPENING}, 'ACTIVE')" for ref in refs)
    cluster.psql(
        "payment-db",
        f"INSERT INTO mock_core_bank.account (id, customer_ref, account_ref, currency, balance, status) VALUES {rows};",
    )
    return refs


def make_due(refs: list[str]) -> None:
    """Mỗi tài khoản một hợp đồng ACTIVE và một kỳ phí đến hạn hôm nay. Số hợp đồng lấy luôn mã tài khoản."""
    policies = [(uuid.uuid4(), ref) for ref in refs]
    policy_rows = ", ".join(
        f"('{policy}', '{ref}', '{PRODUCT}', '{CUSTOMER}', '{ref}', 'ACTIVE', 200000000, {PREMIUM}, 'VND', 'MONTHLY', "
        "30, current_date - 30, current_date + 365)"
        for policy, ref in policies
    )
    schedule_rows = ", ".join(
        f"('{uuid.uuid4()}', '{policy}', 1, (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date, {PREMIUM}, 'VND', "
        "'SCHEDULED', 0, now())"
        for policy, _ in policies
    )
    cluster.psql(
        "policy-db",
        f"""BEGIN;
        INSERT INTO policy.product (code, name, line_of_business)
        VALUES ('{PRODUCT}', 'Kịch bản trên k3d', 'HEALTH') ON CONFLICT DO NOTHING;
        INSERT INTO policy.policy (id, policy_number, product_code, customer_ref, debit_account_ref, status,
            sum_insured, premium_amount, currency, payment_frequency, grace_period_days, effective_date, expiry_date)
        VALUES {policy_rows};
        INSERT INTO policy.premium_schedule (id, policy_id, installment_no, due_date, amount, currency, status,
            collect_attempts, next_attempt_at)
        VALUES {schedule_rows};
        COMMIT;""",
    )


def seed(run: str, count: int) -> None:
    # Tài khoản trước: kỳ phí có trước thì job thu ngay, và ngân hàng từ chối vĩnh viễn tài khoản không tồn tại
    make_due(open_accounts(run, count))


class Repeat:
    """Gọi `action` mỗi giây ở luồng riêng cho tới khi ra khỏi `with`. Lỗi của nó làm hỏng cả khối: thiếu tải hay thiếu
    số đo thì kịch bản không chứng minh được gì."""

    def __init__(self, action: Callable[[], object]) -> None:
        self.times = 0
        self._action = action
        self._stop = threading.Event()
        self._error: Exception | None = None
        self._thread = threading.Thread(target=self._loop, daemon=True)

    def _loop(self) -> None:
        try:
            while not self._stop.is_set():
                self._action()
                self.times += 1
                self._stop.wait(1)
        except Exception as e:  # lỗi nào cũng làm mất tải hoặc số đo, VD OSError khi máy hết bộ nhớ
            self._error = e

    def __enter__(self) -> "Repeat":
        self._thread.start()
        return self

    def __exit__(self, kind: object, *_: object) -> None:
        self._stop.set()
        self._thread.join()
        if self._error and kind is None:
            raise self._error


def wait_for[T](what: str, condition: Callable[[], T], timeout_s: int, every_s: float = 1) -> T:
    deadline = time.monotonic() + timeout_s
    while not (met := condition()):
        if time.monotonic() > deadline:
            raise ClusterError(f"Chờ {timeout_s} giây vẫn không thấy: {what}")
        time.sleep(every_s)
    return met


def wait_settled(run: str, expected: int, timeout_s: int) -> None:
    """Chờ mọi kỳ PAID và outbox gửi hết: Policy nhận được sự kiện trước khi Payment kịp đánh dấu SENT."""
    deadline = time.monotonic() + timeout_s
    while True:
        rows = cluster.psql(
            "policy-db",
            f"""SELECT s.status, count(*) FROM policy.premium_schedule s JOIN policy.policy p ON p.id = s.policy_id
            WHERE p.policy_number LIKE '{run}-%' GROUP BY 1;""",
        )
        statuses = {status: int(count) for status, count in rows}
        waiting = unsent()
        if statuses == {"PAID": expected} and not any(waiting.values()):
            return
        if time.monotonic() > deadline:
            raise ClusterError(
                f"Sau {timeout_s} giây vẫn chưa thu xong {expected} kỳ: {tally(statuses)}; "
                f"outbox chưa gửi: {', '.join(f'{db} {tally(c)}' for db, c in waiting.items() if c) or 'không'}"
            )
        time.sleep(1)


def settle(run: str, expected: int, timeout_s: int) -> list[str]:
    """Chờ thu xong rồi đối chiếu sổ. Quá giờ vẫn đối chiếu: biết kỳ nào sai mới tìm được nguyên nhân."""
    late = []
    try:
        wait_settled(run, expected, timeout_s)
    except ClusterError as e:
        late.append(str(e))
    return late + violations(run, expected)


def new_run() -> str:
    return f"K8S-{uuid.uuid4().hex[:6]}"


def bank_clock() -> float:
    """Giờ của máy chạy container, cùng đồng hồ với giờ ghi sổ. Đồng hồ Windows có thể lệch với nó."""
    return float(cluster.psql("payment-db", "SELECT extract(epoch FROM clock_timestamp());")[0][0])


def debit_times(run: str) -> list[float]:
    rows = cluster.psql(
        "payment-db",
        f"""SELECT extract(epoch FROM l.booked_at) FROM mock_core_bank.ledger_entry l
        JOIN mock_core_bank.account a ON a.id = l.account_id
        WHERE a.account_ref LIKE '{run}-%' AND l.direction = 'D' ORDER BY 1;""",
    )
    return [float(row[0]) for row in rows]


def split(times: list[float], start: float, end: float) -> tuple[int, int, int]:
    """Số lệnh trừ tiền trước, trong và sau khoảng [start, end)."""
    before = sum(t < start for t in times)
    after = sum(t >= end for t in times)
    return before, len(times) - before - after, after


def quiet_phases(counts: tuple[int, int, int]) -> list[str]:
    phases = zip(("trước", "trong", "sau"), counts, strict=True)
    return [f"không có lệnh trừ tiền nào {phase} lúc thay pod" for phase, count in phases if not count]


def longest_pause(times: list[float], start: float, end: float) -> float:
    """Khoảng dài nhất trong [start, end) mà không có lệnh trừ tiền nào, tính cả hai đầu."""
    marks = [start, *(t for t in times if start <= t < end), end]
    return max(later - earlier for earlier, later in pairwise(marks))


def stalls(times: list[float], start: float, end: float) -> list[str]:
    pause = longest_pause(times, start, end)
    return [f"thu phí đứng {pause:.0f} giây, cho phép tối đa {STALL_S}"] if pause > STALL_S else []


def restarts(service: str) -> dict[str, int]:
    """Mọi pod của một service, kể cả pod đang tắt, và số lần container của nó khởi động lại."""
    listed = kubectl("-n", NAMESPACE, "get", "pods", "-l", f"app.kubernetes.io/name={service}", "-o", "json")
    return {
        pod["metadata"]["name"]: sum(c["restartCount"] for c in pod["status"].get("containerStatuses", []))
        for pod in json.loads(listed)["items"]
    }


def first_stop(events: str, pods: set[str]) -> float:
    """Lúc pod đầu tiên trong `pods` bắt đầu tắt, theo các sự kiện Killing của cụm. Đọc lại sau khi thay xong chứ không
    hỏi cụm liên tục trong lúc thay: khi đó node đang hết CPU vì các JVM khởi động."""
    stops = [e["firstTimestamp"] for e in json.loads(events)["items"] if e["involvedObject"]["name"] in pods]
    if not stops:
        raise ClusterError("Trong sự kiện của cụm không thấy pod cũ nào tắt")
    return min(datetime.fromisoformat(at).timestamp() for at in stops)


def replicas(service: str) -> int:
    return int(kubectl("-n", NAMESPACE, "get", f"deployment/{service}", "-o", "jsonpath={.spec.replicas}"))


def wait_steady() -> None:
    """Chờ thay pod xong và pod cũ tắt hẳn: `rollout status` báo xong khi pod cũ còn đang tắt và vẫn có thể trừ tiền."""
    for service in MONEY_SERVICES:
        kubectl("-n", NAMESPACE, "rollout", "status", f"deployment/{service}", "--timeout=300s")
    wait_for("pod cũ tắt hẳn", lambda: all(len(restarts(s)) == replicas(s) for s in MONEY_SERVICES), 90)


def rolling_update() -> list[str]:
    """Thay toàn bộ pod Payment và Policy trong lúc kỳ phí vẫn đến hạn đều đặn."""
    run = new_run()
    old = {pod for service in MONEY_SERVICES for pod in restarts(service)}
    with Repeat(lambda: seed(run, 1)) as load:
        wait_for("lệnh trừ tiền đầu tiên", lambda: debit_times(run), 120)
        kubectl("-n", NAMESPACE, "rollout", "restart", *(f"deployment/{service}" for service in MONEY_SERVICES))
        wait_steady()
        end = bank_clock()  # từ đây mọi lệnh trừ tiền là của pod mới
        time.sleep(5)
    found = settle(run, load.times, SETTLE_S)
    # Chưa pod cũ nào tắt thì việc thu phí chưa bị đụng tới, lệnh trừ tiền lúc đó chưa chứng minh được gì
    start = first_stop(
        kubectl("-n", NAMESPACE, "get", "events", "--field-selector", "reason=Killing", "-o", "json"), old
    )
    times = debit_times(run)
    counts = split(times, start, end)
    print(
        f"      các pod cũ tắt trong {end - start:.0f} giây; lệnh trừ tiền trước/trong/sau: {counts}; "
        f"lặng lâu nhất {longest_pause(times, start, end):.0f} giây"
    )
    if kept := old & {pod for service in MONEY_SERVICES for pod in restarts(service)}:
        found.append(f"pod chưa được thay: {', '.join(sorted(kept))}")
    return found + quiet_phases(counts) + stalls(times, start, end)


def bad_release() -> list[str]:
    """Triển khai một bản không khởi động được rồi quay lui. Pod cũ phải thu phí như không có gì xảy ra."""
    run = new_run()
    old = set(restarts("payment-service"))
    ready: list[int] = []

    def count_ready() -> None:
        ready.append(int(kubectl("-n", NAMESPACE, "get", PAYMENT, "-o", "jsonpath={.status.readyReplicas}") or 0))

    with Repeat(lambda: seed(run, 1)) as load, Repeat(count_ready):
        wait_for("lệnh trừ tiền đầu tiên", lambda: debit_times(run), 120)
        start = bank_clock()
        kubectl("-n", NAMESPACE, "set", "env", PAYMENT, "DB_HOST=khong-ton-tai")
        try:
            wait_for(
                "pod của bản lỗi khởi động lại",
                lambda: any(count for pod, count in restarts("payment-service").items() if pod not in old),
                240,
            )
            end = bank_clock()
        finally:
            kubectl("-n", NAMESPACE, "rollout", "undo", PAYMENT)
        wait_steady()
    found = settle(run, load.times, SETTLE_S)
    times = debit_times(run)
    _, during, _ = split(times, start, end)
    print(
        f"      bản lỗi tồn tại {end - start:.0f} giây; {during} lệnh trừ tiền trong lúc đó, "
        f"lặng lâu nhất {longest_pause(times, start, end):.0f} giây; ít nhất {min(ready)}/{len(old)} pod sẵn sàng"
    )
    if min(ready) < len(old):
        found.append(f"có lúc chỉ còn {min(ready)}/{len(old)} pod Payment sẵn sàng")
    if set(restarts("payment-service")) != old:
        found.append("pod Payment đang phục vụ đã bị thay vì một bản lỗi")
    if not during:
        found.append("không có lệnh trừ tiền nào trong lúc bản lỗi còn đó")
    return found + stalls(times, start, end)


class Locked:
    """Giữ một khóa trong DB của Payment, để tiến trình Payment treo đúng ở bước cần thử."""

    NAME = "k8s-lock"

    def __init__(self, statement: str) -> None:
        # pg_sleep là lưới an toàn: script chết giữa chừng thì khóa tự nhả sau 2 phút
        sql = f"""SET application_name = '{self.NAME}';
        BEGIN;
        {statement};
        SELECT pg_sleep(120);"""
        self._thread = threading.Thread(target=self._hold, args=(sql,), daemon=True)

    @staticmethod
    def _hold(sql: str) -> None:
        with contextlib.suppress(ClusterError):  # __exit__ ngắt phiên này nên psql luôn thoát với lỗi
            cluster.psql("payment-db", sql)

    def _on_session(self, action: str) -> list[list[str]]:
        return cluster.psql(
            "payment-db",
            f"SELECT {action} FROM pg_stat_activity WHERE application_name = '{self.NAME}' AND wait_event = 'PgSleep';",
        )

    def __enter__(self) -> None:
        self._thread.start()
        wait_for("khóa trong DB của Payment", lambda: self._on_session("pid"), 15, every_s=0.2)

    def __exit__(self, *_: object) -> None:
        self._on_session("pg_terminate_backend(pid)")
        self._thread.join(timeout=10)


def premium_partitions(metrics: str) -> int:
    """Số partition PremiumDue mà một pod đang đọc, theo số liệu Prometheus của nó."""
    return len(re.findall(PREMIUM_LAG, metrics, re.MULTILINE))


def on_node(*command: str) -> str:
    return cluster.run("docker", "exec", NODE, *command).strip()


def java_pid(pod: str) -> str:
    """PID trên node của tiến trình trong pod."""
    container = on_node("crictl", "ps", "-q", "--name", "^app$", "--label", f"io.kubernetes.pod.name={pod}")
    return str(json.loads(on_node("crictl", "inspect", container))["info"]["pid"])


def busiest_payment_pod() -> str:
    """Pod đọc nhiều partition nhất. Giết pod không đọc partition nào thì không có lệnh trừ tiền nào bị bỏ dở."""
    held = {
        pod: premium_partitions(
            kubectl("-n", NAMESPACE, "exec", pod, "--", "wget", "-qO-", "http://localhost:8082/actuator/prometheus")
        )
        for pod in restarts("payment-service")
    }
    return max(held, key=lambda pod: held[pod])


def abandoned_debits(run: str) -> int:
    """Payment bị bỏ dở ở PROCESSING, được đối soát chốt là ngân hàng chưa nhận, rồi kỳ đó thu lại được. Payment ở pod
    còn sống thì đi qua UNKNOWN nên không tính."""
    return int(
        cluster.psql(
            "payment-db",
            f"""SELECT count(*) FROM payment.payment p
            WHERE p.debit_account_ref LIKE '{run}-%' AND p.status = 'FAILED' AND p.failure_code = 'BANK_NOT_RECEIVED'
              AND NOT EXISTS (SELECT 1 FROM payment.payment_status_history h
                              WHERE h.payment_id = p.id AND h.to_status = 'UNKNOWN')
              AND EXISTS (SELECT 1 FROM payment.payment later
                          WHERE later.premium_schedule_id = p.premium_schedule_id AND later.status = 'SUCCEEDED');""",
        )[0][0]
    )


def processing(run: str) -> int:
    return int(
        cluster.psql(
            "payment-db",
            f"SELECT count(*) FROM payment.payment WHERE debit_account_ref LIKE '{run}-%' AND status = 'PROCESSING';",
        )[0][0]
    )


def charged_but_unrecorded(run: str) -> int:
    """Payment còn ở PROCESSING trong khi ngân hàng đã trừ tiền."""
    return int(
        cluster.psql(
            "payment-db",
            f"""SELECT count(*) FROM payment.payment p
            JOIN mock_core_bank.debit_request r ON r.external_ref = p.id AND r.result = 'SUCCEEDED'
            WHERE p.debit_account_ref LIKE '{run}-%' AND p.status = 'PROCESSING';""",
        )[0][0]
    )


def crash_mid_debit() -> list[str]:
    """Giết một tiến trình Payment bằng SIGKILL khi lệnh trừ tiền còn chờ ngân hàng: tiền chưa bị trừ, phải thu lại."""
    run = new_run()
    before = restarts("payment-service")
    if len(before) < 2:
        raise ClusterError("Cần hai pod Payment để một pod sống tiếp: triển khai bằng K8S_OVERLAY=ci")
    victim = busiest_payment_pod()
    pid = java_pid(victim)
    refs = open_accounts(run, 30)
    # Khóa các tài khoản thì lệnh trừ tiền treo ở ngân hàng giả
    with Locked(f"SELECT 1 FROM mock_core_bank.account WHERE account_ref LIKE '{run}-%' FOR UPDATE"):
        make_due(refs)
        # Mỗi partition một lệnh đang treo. Ngân hàng giả bỏ cuộc sau 5 giây chờ khóa, nên phải giết ngay
        wait_for("3 lệnh trừ tiền đang chờ ngân hàng", lambda: processing(run) >= 3, 60, every_s=0.2)
        on_node("kill", "-9", pid)
        killed = bank_clock()
    wait_for("Kubernetes khởi động lại container", lambda: restarts("payment-service")[victim] > before[victim], 60)
    found = settle(run, len(refs), 360)
    abandoned = abandoned_debits(run)
    print(f"      {abandoned} lệnh trừ tiền bị bỏ dở; đối chiếu sổ {bank_clock() - killed:.0f} giây sau khi pod chết")
    if not abandoned:
        found.append("không có lệnh trừ tiền nào bị bỏ dở, nên chưa chứng minh được gì")
    return found


def crash_after_debit() -> list[str]:
    """Giết mọi tiến trình Payment khi ngân hàng đã trừ tiền mà Payment chưa kịp ghi. Đây là lúc dễ trừ hai lần nhất:
    đối soát phải hỏi ngân hàng và nhận ra tiền đã trừ. Coi như chưa trừ rồi thu lại thì sổ cái có hai bút toán."""
    run = new_run()
    before = restarts("payment-service")
    pids = [java_pid(pod) for pod in before]
    refs = open_accounts(run, 30)
    # Payment ghi kết quả và sự kiện trong cùng một transaction, nên chặn ghi outbox là chặn cả kết quả
    with Locked("LOCK TABLE payment.outbox_event IN SHARE MODE"):
        make_due(refs)
        wait_for("3 lệnh đã trừ tiền mà Payment chưa ghi", lambda: charged_but_unrecorded(run) >= 3, 60, every_s=0.2)
        on_node("kill", "-9", *pids)
        killed = bank_clock()
        abandoned = charged_but_unrecorded(run)  # khóa còn giữ, nên không lệnh nào kịp ghi xong
    wait_for(
        "Kubernetes khởi động lại mọi container",
        lambda: all(count > before[pod] for pod, count in restarts("payment-service").items()),
        120,
    )
    found = settle(run, len(refs), SETTLE_S)
    print(
        f"      {abandoned} kỳ đã bị trừ tiền mà chưa được ghi lúc pod chết; đối chiếu sổ "
        f"{bank_clock() - killed:.0f} giây sau đó"
    )
    if not abandoned:
        found.append("không có kỳ nào đã trừ tiền mà chưa ghi, nên chưa chứng minh được gì")
    return found


SCENARIOS = {
    "rolling-update": rolling_update,
    "bad-release": bad_release,
    "crash-mid-debit": crash_mid_debit,
    "crash-after-debit": crash_after_debit,
}


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Chứng minh không trừ tiền hai lần khi cụm thay đổi")
    parser.add_argument("--only", action="append", choices=SCENARIOS, help="chỉ chạy kịch bản này, lặp lại được")
    chosen = parser.parse_args(argv).only or list(SCENARIOS)
    failed = 0
    for name in chosen:
        began = time.monotonic()
        try:
            wait_steady()
            found = SCENARIOS[name]()
        except ClusterError as e:
            found = [str(e)]
        failed += bool(found)
        print(f"{'HỎNG ' if found else 'đạt  '} {name} ({time.monotonic() - began:.0f} giây)")
        for problem in found:
            print(f"      {problem}")
    print(f"{len(chosen) - failed}/{len(chosen)} kịch bản đạt")
    return 1 if failed else 0


if __name__ == "__main__":
    cluster.use_utf8()
    sys.exit(main(sys.argv[1:]))
