"""PreToolUse: chặn các thao tác vi phạm quy tắc dự án TRƯỚC khi chúng xảy ra.

- Sửa migration Flyway/Alembic đã có trên main (checksum đổi → Flyway validate lỗi ở mọi môi trường).
- Ghi file bí mật (.env, khóa riêng) hoặc file sinh tự động trong target/.
- Lệnh Bash nguy hiểm: push thẳng/force lên main, flyway clean, xóa volume dữ liệu local.

Exit 2 = chặn, nội dung stderr được đưa lại cho Claude.
"""

from __future__ import annotations

import re
from pathlib import PurePosixPath

from _common import block, file_on_main, read_input, rel_path

MIGRATION_RE = re.compile(
    r"^services/[^/]+/src/main/resources/db/migration(?:-local)?/V\d+__[^/]+\.sql$"
    r"|^services/ai-intelligent-service/alembic/versions/[^/]+\.py$"
)
SECRET_NAME_RE = re.compile(r"^\.env(\..+)?$|\.(pem|key|p12|jks)$")

DANGEROUS_BASH = [
    (
        re.compile(
            r"\bgit\s+push\b[^\n;&|]*\s(--force\b|--force-with-lease\b|-f\b)[^\n;&|]*\b(main|master)(?![\w/.-])"
            r"|\bgit\s+push\b[^\n;&|]*\s(main|master)(?![\w/.-])[^\n;&|]*\s(--force\b|--force-with-lease\b|-f\b)"
        ),
        "Không force-push lên main.",
    ),
    (
        re.compile(r"\bgit\s+push\b[^\n;&|]*\s(origin\s+)?(HEAD:)?(refs/heads/)?(main|master)(?![\w/.-])"),
        "Không push thẳng lên main: đẩy nhánh feature và mở Pull Request (CI phải xanh trước khi merge).",
    ),
    (re.compile(r"flyway[:\s]+clean\b"), "flyway clean xóa toàn bộ schema: không chạy từ Claude."),
    (
        re.compile(r"\bmake\s+infra-reset\b|\bdocker[\s-]+compose\b[^\n;&|]*\bdown\b[^\n;&|]*\s(-v|--volumes)\b"),
        "Lệnh này xóa volume dữ liệu local (Postgres, Kafka). Hãy để Thien tự chạy nếu thật sự cần.",
    ),
]


def check_file(rel: str) -> None:
    name = PurePosixPath(rel).name
    if name != ".env.example" and (SECRET_NAME_RE.search(name) or rel.startswith("secrets/")):
        block(f"[guard] Chặn ghi `{rel}`: file bí mật không do Claude tạo/sửa. Dùng `.env.example` cho mẫu.")
    if "/target/" in rel or rel.startswith("target/"):
        block(f"[guard] `{rel}` là file sinh tự động (Maven target/). Sửa nguồn (VD contracts/events/*.avsc).")
    if MIGRATION_RE.match(rel) and file_on_main(rel) is not None:
        block(
            f"[guard] `{rel}` đã có trên main nên BẤT BIẾN (Flyway lưu checksum; sửa sẽ làm `validate` lỗi "
            "ở mọi DB đã chạy nó). Hãy tạo migration mới với số version kế tiếp, "
            "VD V6__mo_ta_ngan.sql (ADR-0008, G1)."
        )


def check_bash(command: str) -> None:
    for pattern, reason in DANGEROUS_BASH:
        if pattern.search(command):
            block(f"[guard] Chặn lệnh: {reason}\nLệnh: {command}")


def main() -> None:
    data = read_input()
    tool = data.get("tool_name", "")
    tool_input = data.get("tool_input") or {}
    if tool == "Bash":
        check_bash(tool_input.get("command", ""))
        return
    rel = rel_path(tool_input.get("file_path") or tool_input.get("notebook_path"))
    if rel:
        check_file(rel)


if __name__ == "__main__":
    main()
