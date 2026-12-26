"""Tạo kỳ phí đến hạn trên cụm k3d rồi chứng minh mỗi kỳ bị trừ tiền đúng một lần (ADR-0021).

Mỗi lần chạy có một tiền tố `run` riêng trong mã tài khoản và số hợp đồng, nên chỉ đếm dữ liệu của chính nó. Outbox và
DLT thì đếm toàn hệ thống: một sự kiện kẹt lại là lỗi, dù của lần chạy nào.
"""

import threading
import time
import uuid
from collections import Counter
from dataclasses import dataclass
from decimal import Decimal

import cluster
from cluster import ClusterError
from deploy import register

PREMIUM = 500_000
OPENING = 5_000_000
PRODUCT = "HEALTH_K8S"
CUSTOMER = "CIF-K8S-0001"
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


class Load:
    """Thêm một kỳ phí mỗi giây cho tới khi ra khỏi `with`."""

    def __init__(self, run: str) -> None:
        self.seeded = 0
        self._run = run
        self._stop = threading.Event()
        self._error: ClusterError | None = None
        self._thread = threading.Thread(target=self._keep_seeding, daemon=True)

    def _keep_seeding(self) -> None:
        try:
            while not self._stop.is_set():
                seed(self._run, 1)
                self.seeded += 1
                self._stop.wait(1)
        except ClusterError as e:
            self._error = e

    def __enter__(self) -> "Load":
        self._thread.start()
        return self

    def __exit__(self, *_: object) -> None:
        self._stop.set()
        self._thread.join()
        if self._error:
            raise ClusterError(f"Không thêm được kỳ phí: {self._error}")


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
