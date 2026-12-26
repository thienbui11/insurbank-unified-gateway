"""Test bước đăng ký schema (register.py) với một Schema Registry giả, chạy cùng `make contracts-test`."""

import contextlib
import io
import json
import re
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest import mock

import register

ROOT = Path(__file__).resolve().parents[1]
EVENTS = ROOT / "contracts" / "events"


class FakeRegistry(ThreadingHTTPServer):
    """Ghi lại mọi lời gọi. `rejects`: subject bị từ chối như khi schema không tương thích. `slow_replies`: số lời gọi
    đầu tiên gặp lỗi mà Registry thật trả khi Kafka chậm."""

    def __init__(self, rejects: str | None = None, slow_replies: int = 0) -> None:
        super().__init__(("127.0.0.1", 0), _Handler)
        self.rejects = rejects
        self.slow_replies = slow_replies
        self.calls: list[tuple[str, dict]] = []
        threading.Thread(target=self.serve_forever, daemon=True).start()

    @property
    def url(self) -> str:
        return f"http://127.0.0.1:{self.server_address[1]}"

    def __exit__(self, *args: object) -> None:
        self.shutdown()
        super().__exit__(*args)


class _Handler(BaseHTTPRequestHandler):
    server: FakeRegistry

    def do_POST(self) -> None:
        subject = self.path.removeprefix("/subjects/").removesuffix("/versions")
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.calls.append((subject, body))
        if len(self.server.calls) <= self.server.slow_replies:
            self._reply(500, {"error_code": 50002, "message": "Register operation timed out"})
        elif subject == self.server.rejects:
            self._reply(409, {"error_code": 409, "message": "Schema being registered is incompatible"})
        else:
            self._reply(200, {"id": len(self.server.calls)})

    def _reply(self, status: int, body: dict) -> None:
        payload = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *args: object) -> None:
        pass


def run_main(url: str) -> tuple[int, str]:
    err = io.StringIO()
    with contextlib.redirect_stderr(err), contextlib.redirect_stdout(io.StringIO()):
        code = register.main(["--registry", url])
    return code, err.getvalue()


class RegisterTest(unittest.TestCase):
    def test_registers_every_contract_for_its_topic_and_dead_letter_topic(self) -> None:
        with FakeRegistry() as registry:
            done = register.register(registry.url, EVENTS)

        expected = {
            f"{topic}{suffix}-value": (EVENTS / file).read_text(encoding="utf-8")
            for topic, file in register.TOPICS.items()
            for suffix in ("", ".DLT")
        }
        self.assertEqual({subject: body["schema"] for subject, body in registry.calls}, expected)
        self.assertEqual(len(registry.calls), 8)
        self.assertEqual({subject for subject, _ in done}, set(expected))

    def test_retries_while_the_registry_is_slow(self) -> None:
        """Registry chỉ chờ Kafka 500 ms: máy đang nghẽn là lần đăng ký đầu lỗi 500, lần sau được."""
        with mock.patch.object(register, "RETRY_DELAY_S", 0), FakeRegistry(slow_replies=2) as registry:
            done = register.register(registry.url, EVENTS)

        self.assertEqual(len(done), 8)
        self.assertEqual(len(registry.calls), 10)

    def test_gives_up_when_the_registry_stays_broken(self) -> None:
        with mock.patch.object(register, "RETRY_DELAY_S", 0), FakeRegistry(slow_replies=99) as registry:
            code, err = run_main(registry.url)

        self.assertEqual(code, 1)
        self.assertIn("timed out", err)
        self.assertEqual(len(registry.calls), register.ATTEMPTS)

    def test_stops_at_the_first_rejected_schema(self) -> None:
        subject = "insurbank.payment.failed.v1-value"
        with FakeRegistry(rejects=subject) as registry:
            code, err = run_main(registry.url)

        self.assertEqual(code, 1)
        self.assertIn(subject, err)
        self.assertIn("incompatible", err)
        self.assertEqual(registry.calls[-1][0], subject)

    def test_reports_an_unreachable_registry_without_a_stack_trace(self) -> None:
        with FakeRegistry() as registry:
            url = registry.url
        code, err = run_main(url)

        self.assertEqual(code, 1)
        self.assertIn(url, err)
        self.assertNotIn("Traceback", err)


class TopicListTest(unittest.TestCase):
    """Thêm một sự kiện mà quên một nơi thì lần gửi đầu tiên mới lỗi; bắt ở đây."""

    def test_every_contract_has_a_topic(self) -> None:
        self.assertEqual(sorted(register.TOPICS.values()), sorted(p.name for p in EVENTS.glob("*.avsc")))

    def test_matches_the_topics_compose_creates(self) -> None:
        compose = (ROOT / "infra" / "docker" / "docker-compose.yml").read_text(encoding="utf-8")
        created = re.search(r"for t in ([^;]+);", compose)
        self.assertEqual(sorted(register.TOPICS), sorted(created[1].split()))


if __name__ == "__main__":
    unittest.main()
