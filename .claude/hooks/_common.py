"""Tiện ích dùng chung cho các hook Claude Code của InsurBank.

Chỉ dùng thư viện chuẩn để chạy được qua `uv run --no-project` trên Linux, macOS và
Windows (Git Bash) mà không cần cài thêm gì.
"""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

PROJECT_DIR = Path(os.environ.get("CLAUDE_PROJECT_DIR") or Path(__file__).resolve().parents[2])
STATE_DIR = PROJECT_DIR / ".claude" / "state"
DIRTY_FILE = STATE_DIR / "dirty-targets.txt"
ATTEMPT_FILE = STATE_DIR / "stop-attempts.txt"

JAVA_SERVICES = ("payment-service", "policy-service", "api-gateway")
PY_SERVICE = "ai-intelligent-service"
# Service Java nào sinh class Avro từ contracts/events (thay .avsc phải build lại)
AVRO_CONSUMERS = ("payment-service", "policy-service")


def read_input() -> dict:
    try:
        return json.load(sys.stdin)
    except json.JSONDecodeError:
        return {}


def rel_path(file_path: str | None) -> str | None:
    """Đường dẫn tương đối so với gốc repo, dùng dấu '/' trên mọi hệ điều hành."""
    if not file_path:
        return None
    p = Path(file_path)
    if not p.is_absolute():
        p = PROJECT_DIR / p
    try:
        return p.resolve().relative_to(PROJECT_DIR.resolve()).as_posix()
    except ValueError:
        return None  # file nằm ngoài repo


def target_of(rel: str) -> str | None:
    """Đơn vị build của một file: tên service, 'contracts' hoặc None."""
    m = re.match(r"services/([^/]+)/", rel)
    if m:
        return m.group(1)
    if rel.startswith("contracts/"):
        return "contracts"
    return None


def load_dirty() -> set[str]:
    if not DIRTY_FILE.exists():
        return set()
    return {line.strip() for line in DIRTY_FILE.read_text(encoding="utf-8").splitlines() if line.strip()}


def save_dirty(targets: set[str]) -> None:
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    DIRTY_FILE.write_text("\n".join(sorted(targets)) + ("\n" if targets else ""), encoding="utf-8")


def which(cmd: str) -> str | None:
    # shutil.which tìm cả mvn.cmd / uv.exe trên Windows
    return shutil.which(cmd)


def run(cmd: list[str], cwd: Path, timeout: int = 600) -> tuple[int, str]:
    exe = which(cmd[0])
    if exe is None:
        return 127, f"Không tìm thấy lệnh `{cmd[0]}` trên PATH."
    try:
        proc = subprocess.run(  # noqa: S603 - lệnh cố định do hook dựng, không lấy từ input
            [exe, *cmd[1:]],
            cwd=cwd,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
        )
    except subprocess.TimeoutExpired:
        return 124, f"`{' '.join(cmd)}` quá {timeout}s."
    return proc.returncode, (proc.stdout or "") + (proc.stderr or "")


def git(*args: str) -> tuple[int, str]:
    return run(["git", *args], cwd=PROJECT_DIR, timeout=30)


def file_on_main(rel: str) -> str | None:
    """Nội dung file trên origin/main (hoặc main nếu chưa có remote); None nếu không tồn tại."""
    for ref in ("origin/main", "main"):
        code, out = git("show", f"{ref}:{rel}")
        if code == 0:
            return out
    return None


def block(message: str) -> None:
    """Exit code 2: Claude Code chặn thao tác (PreToolUse/Stop) hoặc đưa lỗi cho Claude sửa (PostToolUse)."""
    print(message, file=sys.stderr)
    sys.exit(2)


def notify_user(message: str) -> None:
    """Không chặn, chỉ hiện cảnh báo cho người dùng."""
    print(json.dumps({"systemMessage": message}, ensure_ascii=False))
    sys.exit(0)


def tail(text: str, lines: int = 60) -> str:
    return "\n".join(text.strip().splitlines()[-lines:])
