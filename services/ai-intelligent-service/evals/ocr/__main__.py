"""CLI bộ chấm điểm OCR.

    uv run python -m evals.ocr run --dataset ../../mock-data/claims/generated/gen1-seed20261115/golden \
        --extractor fake:PERFECT

Tuần 5 chỉ có extractor giả (`fake:<HỒ SƠ>`); Gemini và Ollama thêm ở tuần 6. Báo cáo mặc định ghi vào
`<dataset>/reports/<extractor>/`, nằm trong thư mục `generated/` đã gitignore.
"""

import argparse
import sys
from datetime import UTC, datetime
from pathlib import Path

from evals._console import use_utf8_console
from evals.ocr.dataset import answers, load_dataset
from evals.ocr.report import build_report, write_report
from evals.ocr.runner import run_sync
from insurbank_ai.infrastructure.fakes.fake_vision_extractor import FakeProfile, FakeVisionExtractor


def main(argv: list[str] | None = None) -> int:
    use_utf8_console()
    parser = argparse.ArgumentParser(prog="python -m evals.ocr", description="Chấm điểm OCR hóa đơn")
    commands = parser.add_subparsers(dest="command", required=True)
    run_cmd = commands.add_parser("run", help="Chạy một extractor trên một bộ dữ liệu đã build")
    run_cmd.add_argument("--dataset", type=Path, required=True, help="Thư mục chứa manifest.jsonl")
    run_cmd.add_argument(
        "--extractor",
        required=True,
        choices=[f"fake:{p.value}" for p in FakeProfile],
        help="Tuần 5 chỉ có extractor giả",
    )
    run_cmd.add_argument("--seed", type=int, default=0, help="Seed lỗi đọc của extractor giả")
    run_cmd.add_argument("--out", type=Path, default=None)
    args = parser.parse_args(argv)

    dataset = load_dataset(args.dataset)
    profile = FakeProfile(args.extractor.removeprefix("fake:"))
    extractor = FakeVisionExtractor(answers(dataset), profile, args.seed)
    result = run_sync(dataset, extractor, extractor.extractor_id)
    report = build_report(dataset, result, datetime.now(UTC))
    # ":" không hợp lệ trong tên thư mục trên Windows.
    out = args.out or args.dataset / "reports" / args.extractor.replace(":", "-")
    _, md_path = write_report(out, report)
    sys.stdout.write(f"{len(result.outcomes)} tài liệu, báo cáo: {md_path}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
