"""Tiện ích dùng chung cho CLI của `evals`."""

import io
import sys


def use_utf8_console() -> None:
    """Console Windows mặc định cp1252, không in được tiếng Việt (help, dòng kết quả)."""
    for stream in (sys.stdout, sys.stderr):
        if isinstance(stream, io.TextIOWrapper):
            stream.reconfigure(encoding="utf-8", errors="replace")
