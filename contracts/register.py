"""Đăng ký hợp đồng sự kiện lên Schema Registry trước khi thay pod (ADR-0020).

Service không tự đăng ký: thiếu bước này thì mọi sự kiện nằm lại ở outbox. Chạy lại bao nhiêu lần cũng được, schema đã
có thì Registry trả lại id cũ. Bản cũ không bị xóa, để quay lui vẫn gửi được.

Chạy: `python contracts/register.py --registry http://localhost:8085`. Mã thoát 1 khi có schema bị từ chối hoặc không
gọi được Registry. Chỉ dùng thư viện chuẩn.
"""

import argparse
import json
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

EVENTS_DIR = Path(__file__).resolve().parent / "events"

# Phải khớp danh sách topic của kafka-init trong infra/docker/docker-compose.yml (test_register.py kiểm)
TOPICS = {
    "insurbank.policy.premium-due.v1": "PremiumDue.avsc",
    "insurbank.payment.succeeded.v1": "PaymentSucceeded.avsc",
    "insurbank.payment.failed.v1": "PaymentFailed.avsc",
    "insurbank.claim.approved.v1": "ClaimApproved.avsc",
}


# Registry chỉ chờ Kafka 500 ms rồi trả lỗi 500, dù schema có thể đã được ghi. Gọi lại an toàn: đăng ký trùng thì nhận
# lại id cũ
ATTEMPTS = 5
RETRY_DELAY_S = 2.0


class RegistrationError(RuntimeError):
    """Registry từ chối một schema, hoặc không gọi được."""


def _post(url: str, body: dict, attempts: int = ATTEMPTS) -> dict:
    try:
        return _post_once(url, body)
    except urllib.error.HTTPError as e:
        if e.code < 500 or attempts == 1:  # 4xx là Registry từ chối schema: gọi lại cũng vậy
            raise
    time.sleep(RETRY_DELAY_S)
    return _post(url, body, attempts - 1)


def _post_once(url: str, body: dict) -> dict:
    request = urllib.request.Request(
        url,
        data=json.dumps(body).encode(),
        headers={"Content-Type": "application/vnd.schemaregistry.v1+json"},
    )
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.load(response)


def register(registry_url: str, events_dir: Path) -> list[tuple[str, int]]:
    """Trả `(subject, schema id)` theo thứ tự đăng ký. Dừng ở lỗi đầu tiên: không triển khai với hợp đồng thiếu."""
    done = []
    for topic, file in TOPICS.items():
        schema = (events_dir / file).read_text(encoding="utf-8")
        # Topic .DLT cũng cần subject: consumer ghi message hỏng sang đó bằng cùng serializer
        for subject in (f"{topic}-value", f"{topic}.DLT-value"):
            try:
                reply = _post(f"{registry_url}/subjects/{subject}/versions", {"schema": schema})
            except urllib.error.HTTPError as e:
                reason = e.read().decode("utf-8", errors="replace")
                raise RegistrationError(f"Registry từ chối {subject} (HTTP {e.code}): {reason}") from e
            except OSError as e:  # gồm URLError và hết giờ
                raise RegistrationError(f"Không gọi được Schema Registry ở {registry_url}: {e}") from e
            done.append((subject, reply["id"]))
    return done


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Đăng ký hợp đồng sự kiện lên Schema Registry")
    parser.add_argument("--registry", required=True, help="VD http://localhost:8085")
    args = parser.parse_args(argv)
    try:
        for subject, schema_id in register(args.registry, EVENTS_DIR):
            print(f"{subject}: id {schema_id}")
    except RegistrationError as e:
        print(e, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    # Console Windows mặc định cp1252, in tiếng Việt sẽ văng lỗi
    for stream in (sys.stdout, sys.stderr):
        stream.reconfigure(encoding="utf-8")
    sys.exit(main(sys.argv[1:]))
