"""CLI bộ sinh dữ liệu.

    uv run --group datagen python -m evals.datagen build --set golden
    uv run --group datagen python -m evals.datagen build --set calibration --seed 20261115 --count 300
    uv run python -m evals.datagen build --set calibration --no-render   # không cần trình duyệt

Lần đầu render cần cài Chromium: `uv run --group datagen playwright install chromium`.
"""

import argparse
import io
import sys
from pathlib import Path

from evals.datagen.build import DEFAULT_OUT, DatasetSet, build
from evals.datagen.calibration import DEFAULT_COUNT, DEFAULT_SEED


def main(argv: list[str] | None = None) -> int:
    # Console Windows mặc định cp1252, không in được tiếng Việt (help và dòng kết quả).
    for stream in (sys.stdout, sys.stderr):
        if isinstance(stream, io.TextIOWrapper):
            stream.reconfigure(encoding="utf-8", errors="replace")
    parser = argparse.ArgumentParser(
        prog="python -m evals.datagen", description="Sinh bộ dữ liệu OCR tổng hợp"
    )
    commands = parser.add_subparsers(dest="command", required=True)
    build_cmd = commands.add_parser("build", help="Dựng tập golden hoặc calibration")
    build_cmd.add_argument("--set", dest="dataset", choices=[s.value for s in DatasetSet], required=True)
    build_cmd.add_argument("--seed", type=int, default=DEFAULT_SEED)
    build_cmd.add_argument("--count", type=int, default=DEFAULT_COUNT, help="Số hóa đơn (chỉ calibration)")
    build_cmd.add_argument("--out", type=Path, default=DEFAULT_OUT)
    build_cmd.add_argument(
        "--no-render", action="store_true", help="Chỉ sinh đặc tả và HTML, không render PNG"
    )
    args = parser.parse_args(argv)

    result = build(
        DatasetSet(args.dataset), seed=args.seed, count=args.count, out=args.out, render=not args.no_render
    )
    mode = "PNG" if result.rendered else "HTML (không render)"
    sys.stdout.write(f"{result.documents} hóa đơn, đầu vào {mode}: {result.directory}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
