"""Stop: trước khi Claude kết thúc lượt, build + test các service đã bị sửa trong lượt đó.

- Java: `mvn -B -q test` (compile, Avro codegen, unit test, ArchUnit). Test Testcontainers
  đặt tên *IT nên không chạy ở đây (cần Docker, chạy ở `mvn verify` / CI).
- Python: ruff check, ruff format --check, mypy src evals (cần nhóm datagen), pytest (bỏ integration,
  evals, render).

Lỗi → exit 2: Claude không được dừng mà phải sửa. Sau 3 lần liên tiếp vẫn lỗi thì cho dừng
và báo người dùng, tránh vòng lặp vô hạn. Lỗi tải dependency (mạng) chỉ cảnh báo, không chặn.

Tắt tạm: đặt biến môi trường INSURBANK_SKIP_VERIFY=1.
"""

from __future__ import annotations

import os
import re

from _common import (
    ATTEMPT_FILE,
    JAVA_SERVICES,
    PROJECT_DIR,
    PY_SERVICE,
    block,
    load_dirty,
    notify_user,
    read_input,
    run,
    save_dirty,
    tail,
)

MAX_ATTEMPTS = 3
NETWORK_ERROR_RE = re.compile(
    r"Could not (transfer|resolve) (artifact|dependencies)|Non-resolvable parent POM|"
    r"status code: (403|407|429|5\d\d)|UnknownHostException|Connection (refused|reset)|"
    r"Failed to (download|fetch)|error sending request|dns error",
    re.IGNORECASE,
)


def verify_java(svc: str) -> tuple[str, str]:
    code, out = run(["mvn", "-B", "-q", "-f", f"services/{svc}/pom.xml", "test"], cwd=PROJECT_DIR, timeout=900)
    if code == 0:
        return "ok", ""
    if code == 127:
        return "skip", "chưa cài Maven (mvn) trên PATH"
    if NETWORK_ERROR_RE.search(out):
        return "network", tail(out, 15)
    # Giữ lại các dòng lỗi có ích, bỏ phần log Spring dài
    useful = [ln for ln in out.splitlines() if re.search(r"ERROR|FAIL|Tests run:.*Fail|expected|Caused by", ln)]
    return "fail", "\n".join(useful[-60:]) or tail(out)


def verify_python() -> tuple[str, str]:
    cwd = PROJECT_DIR / "services" / PY_SERVICE
    steps = [
        ["uv", "run", "--frozen", "ruff", "check", "."],
        ["uv", "run", "--frozen", "ruff", "format", "--check", "."],
        ["uv", "run", "--frozen", "--group", "datagen", "mypy", "src", "evals"],
        ["uv", "run", "--frozen", "pytest", "-q", "-x", "--no-header"],
    ]
    for cmd in steps:
        code, out = run(cmd, cwd=cwd, timeout=600)
        if code == 127:
            return "skip", "chưa cài uv trên PATH"
        if code != 0:
            if NETWORK_ERROR_RE.search(out):
                return "network", tail(out, 15)
            return "fail", f"$ {' '.join(cmd[3:])}\n{tail(out, 50)}"
    return "ok", ""


def main() -> None:
    data = read_input()
    if os.environ.get("INSURBANK_SKIP_VERIFY") == "1":
        return
    dirty = load_dirty()
    if not dirty:
        ATTEMPT_FILE.unlink(missing_ok=True)
        return

    failures: list[str] = []
    warnings: list[str] = []
    passed: set[str] = set()
    for target in sorted(dirty):
        if target in JAVA_SERVICES:
            status, detail = verify_java(target)
        elif target == PY_SERVICE:
            status, detail = verify_python()
        else:
            passed.add(target)
            continue
        if status == "ok":
            passed.add(target)
        elif status == "fail":
            failures.append(f"## {target}\n{detail}")
        else:
            warnings.append(
                f"{target}: không kiểm tra được ({'lỗi mạng khi tải dependency' if status == 'network' else detail})"
            )

    save_dirty(dirty - passed)

    if failures:
        attempts = int(ATTEMPT_FILE.read_text() or 0) + 1 if ATTEMPT_FILE.exists() else 1
        if data.get("stop_hook_active") and attempts > MAX_ATTEMPTS:
            ATTEMPT_FILE.unlink(missing_ok=True)
            notify_user(
                f"[verify] Build/test vẫn lỗi sau {MAX_ATTEMPTS} lần sửa ở: "
                + ", ".join(f.splitlines()[0][3:] for f in failures)
                + ". Claude đã dừng để bạn xem."
            )
        ATTEMPT_FILE.parent.mkdir(parents=True, exist_ok=True)
        ATTEMPT_FILE.write_text(str(attempts))
        block(
            f"[verify] Build/test lỗi (lần {attempts}/{MAX_ATTEMPTS}). Sửa rồi mới kết thúc:\n\n"
            + "\n\n".join(failures)
        )

    ATTEMPT_FILE.unlink(missing_ok=True)
    if warnings:
        notify_user("[verify] " + "; ".join(warnings))


if __name__ == "__main__":
    main()
