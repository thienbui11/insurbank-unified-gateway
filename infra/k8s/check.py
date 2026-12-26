"""Kiểm nhanh sau khi triển khai: đăng nhập, quyền chạy, schema, dữ liệu nền và đường mạng.

`rollout status` chỉ biết pod trả lời probe. Những thứ dưới đây hỏng thì mọi pod vẫn báo sẵn sàng.

Chạy: `make k8s-check`, sau `make k8s-deploy`.
"""

import argparse
import json
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable
from pathlib import Path

import cluster
import deploy
from cluster import NAMESPACE, ClusterError, kubectl
from deploy import register

# Gọi từ máy bằng `localhost`: không phải hệ điều hành nào cũng hiểu keycloak.localhost. Token vẫn ghi đúng nơi phát
# hành vì Keycloak dùng KC_HOSTNAME.
TOKEN_URL = "http://localhost:9000/realms/insurbank/protocol/openid-connect/token"
ACCOUNT_URL = (
    "http://localhost:8080/api/payment/v1/accounts/ACCTKN-K8S-CHECK/behavior-features?asOf=2026-12-25"  # không có thật
)
AI_JOB_URL = "http://ai-intelligent-service:8083/v1/ocr/jobs/00000000-0000-0000-0000-000000000000"  # không có thật


def http(url: str, data: bytes | None = None, headers: dict[str, str] | None = None) -> tuple[int, str]:
    request = urllib.request.Request(url, data=data, headers=headers or {})
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            return response.status, response.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode(errors="replace")
    except OSError as e:
        raise ClusterError(f"không gọi được {url}: {e}") from e


def pods(service: str) -> list[dict]:
    """Pod đang phục vụ, bỏ pod đang tắt của lần cập nhật trước."""
    listed = kubectl("-n", NAMESPACE, "get", "pods", "-l", f"app.kubernetes.io/name={service}", "-o", "json")
    alive = [p for p in json.loads(listed)["items"] if "deletionTimestamp" not in p["metadata"]]
    if not alive:
        raise ClusterError(f"không có pod nào của {service}")
    return alive


def exec_in(pod: dict, *command: str) -> str:
    return kubectl("-n", NAMESPACE, "exec", pod["metadata"]["name"], "--", *command).strip()


def service_token(client_secret: str) -> str:
    """Token của chính Policy Service, cùng loại nó dùng để gọi AI và Payment."""
    form = {"grant_type": "client_credentials", "client_id": "policy-service", "client_secret": client_secret}
    status, body = http(TOKEN_URL, data=urllib.parse.urlencode(form).encode())
    if status != 200:
        raise ClusterError(f"Keycloak trả {status} khi xin token")
    return json.loads(body)["access_token"]


def token_is_accepted_through_the_gateway(client_secret: str) -> str | None:
    status, body = http(ACCOUNT_URL, headers={"Authorization": f"Bearer {service_token(client_secret)}"})
    # 404 kèm mã này là câu trả lời của chính Payment: đã qua Gateway, Keycloak và tới DB
    return None if status == 404 and "ACCOUNT_NOT_FOUND" in body else f"mong 404 ACCOUNT_NOT_FOUND, nhận {status}"


# Chạy trong pod với biến môi trường của pod: secret trong pod sai thì phép thử phải hỏng. In mã HTTP khi gọi không có
# token rồi khi có. `od` mã hóa mọi ký tự của secret, để ký tự như & hay + không làm hỏng form
ASK_AI_AS_POLICY = r"""
ask() { wget -S -T 10 -O /dev/null "$@" 2>&1 | sed -n 's/.*HTTP\/1.1 \([0-9]*\).*/\1/p' | head -n 1; }
secret=$(printf %s "$POLICY_SERVICE_CLIENT_SECRET" | od -An -v -tx1 | tr -d '\n' | sed 's/ /%/g')
form="grant_type=client_credentials&client_id=policy-service&client_secret=$secret"
answer=$(wget -q -T 10 -O - --post-data "$form" "$SERVICE_TOKEN_URI" 2>/dev/null)
token=$(printf %s "$answer" | sed -n 's/.*"access_token":"\([^"]*\)".*/\1/p')
echo "$(ask "$1") $([ -n "$token" ] && ask --header "Authorization: Bearer $token" "$1" || echo khong-xin-duoc-token)"
"""


def ai_accepts_the_token_of_policy() -> str | None:
    """Cổng mở chưa đủ: Policy phải xin được token bằng secret của chính nó, và AI phải tải được khóa của Keycloak để
    kiểm token đó. Thiếu một trong hai thì mọi hồ sơ bồi thường đều bị từ chối."""
    answer = exec_in(pods("policy-service")[0], "sh", "-c", ASK_AI_AS_POLICY, "sh", AI_JOB_URL)
    # 404 là câu trả lời của chính AI: token hợp lệ, đủ scope, chỉ là không có job này
    return None if answer == "401 404" else f"không token rồi có token: mong 401 404, nhận {answer}"


def anonymous_is_rejected() -> str | None:
    status, _ = http(ACCOUNT_URL, headers={"Accept": "application/json"})
    return None if status == 401 else f"mong 401, nhận {status}"


def pods_run_as_10001() -> str | None:
    users = {p["metadata"]["name"]: exec_in(p, "id", "-u") for service in deploy.SERVICES for p in pods(service)}
    wrong = {name: user for name, user in users.items() if user != "10001"}
    return f"chạy bằng người dùng khác: {wrong}" if wrong else None


def topics_exist() -> str | None:
    missing = deploy.missing_topics()
    return f"thiếu {', '.join(missing)}" if missing else None


def contracts_are_registered(registry: str) -> str | None:
    """Hỏi đúng câu mà producer hỏi trước khi gửi: schema này đã có dưới subject này chưa."""
    missing = []
    for topic, file in register.TOPICS.items():
        body = json.dumps({"schema": (register.EVENTS_DIR / file).read_text(encoding="utf-8")}).encode()
        for subject in (f"{topic}-value", f"{topic}.DLT-value"):
            status, _ = http(f"{registry}/subjects/{subject}", data=body, headers={"Content-Type": "application/json"})
            if status != 200:
                missing.append(subject)
    return f"chưa đăng ký: {', '.join(missing)}" if missing else None


def policy_rules_are_loaded() -> str | None:
    return None if int(cluster.psql("ai-db", "SELECT count(*) FROM policy_chunks;")[0][0]) else "policy_chunks trống"


def connects(source: str, host: str, port: int) -> bool:
    pod = pods(source)[0]
    if source == "ai-intelligent-service":  # image này không có nc
        attempt = f"python -c \"import socket; socket.create_connection(('{host}', {port}), 3)\" 2>/dev/null"
    else:
        attempt = f"nc -z -w 3 {host} {port}"
    out = exec_in(pod, "sh", "-c", f"{attempt} && echo open || echo closed")
    if out not in ("open", "closed"):
        raise ClusterError(f"không thử được từ {source}: {out}")
    return out == "open"


def network(source: str, host: str, port: int, allowed: bool) -> str | None:
    # Luật mạng tới node trễ hơn pod một chút, nên cho vài giây trước khi kết luận
    for _ in range(5):
        if connects(source, host, port) == allowed:
            return None
        time.sleep(2)
    return "không gọi được" if allowed else "gọi được, đáng lẽ phải bị chặn"


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Kiểm nhanh cụm k3d sau khi triển khai")
    parser.add_argument("--env-file", type=Path, default=deploy.ROOT / ".env.example")
    parser.add_argument("--registry", default="http://localhost:8085")
    args = parser.parse_args(argv)
    env = cluster.read_env(args.env_file)

    def gateway_port(port: int, allowed: bool) -> str | None:
        # Gọi thẳng IP của pod: cổng 8084 không nằm trong Service
        return network("policy-service", pods("api-gateway")[0]["status"]["podIP"], port, allowed)

    checks: list[tuple[str, Callable[[], str | None]]] = [
        (
            "Token của Keycloak dùng được qua Gateway tới Payment",
            lambda: token_is_accepted_through_the_gateway(env["POLICY_SERVICE_CLIENT_SECRET"]),
        ),
        ("Không có token thì bị từ chối", anonymous_is_rejected),
        ("Mọi pod chạy bằng 10001", pods_run_as_10001),
        ("Đủ topic trên Kafka", topics_exist),
        ("Đủ hợp đồng sự kiện trên Registry", lambda: contracts_are_registered(args.registry)),
        ("AI có điều khoản bảo hiểm", policy_rules_are_loaded),
        ("AI nhận token của Policy", ai_accepts_the_token_of_policy),
        ("Policy gọi được Payment", lambda: network("policy-service", "payment-service", 8082, True)),
        # Hai cặp dưới đây: vế gọi được chứng tỏ vế bị chặn là do luật mạng, không phải do phép thử hỏng
        ("AI gọi được database của nó", lambda: network("ai-intelligent-service", "ai-db", 5432, True)),
        ("AI không gọi được Payment", lambda: network("ai-intelligent-service", "payment-service", 8082, False)),
        ("Cổng 8080 của Gateway mở", lambda: gateway_port(8080, True)),
        ("Cổng quản trị 8084 của Gateway bị chặn", lambda: gateway_port(8084, False)),
    ]
    failed = 0
    for name, check in checks:
        try:
            problem = check()
        except ClusterError as e:
            problem = str(e)
        failed += problem is not None
        print(f"đạt   {name}" if problem is None else f"HỎNG  {name}: {problem}")
    print(f"{len(checks) - failed}/{len(checks)} mục đạt")
    return 1 if failed else 0


if __name__ == "__main__":
    cluster.use_utf8()
    sys.exit(main(sys.argv[1:]))
