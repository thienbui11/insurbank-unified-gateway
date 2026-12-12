"""CLI bộ chấm điểm OCR.

    uv run python -m evals.ocr run --dataset ../../mock-data/claims/generated/gen1-seed20261115/golden \
        --extractor fake:PERFECT

`--extractor` nhận `fake:<HỒ SƠ>`, `gemini` hoặc `ollama` (model thật, cấu hình qua `.env`). Bộ chấm gọi
thẳng một extractor, không qua chuỗi dự phòng: mục tiêu là đo đúng một model. Báo cáo mặc định ghi vào
`<dataset>/reports/<extractor>/`, nằm trong thư mục `generated/` đã gitignore.
"""

import argparse
import asyncio
import sys
from dataclasses import replace
from datetime import UTC, datetime
from pathlib import Path

import httpx

from evals._console import use_utf8_console
from evals.ocr.dataset import EvalDataset, answers, load_dataset
from evals.ocr.report import build_report, write_report
from evals.ocr.runner import RunResult, run
from insurbank_ai.application.ports.einvoice import EInvoiceVerificationPort
from insurbank_ai.application.ports.vision import VisionExtractorPort
from insurbank_ai.core.config import Settings, get_settings
from insurbank_ai.infrastructure.einvoice.json_registry import JsonEInvoiceRegistry
from insurbank_ai.infrastructure.fakes.fake_vision_extractor import FakeProfile, FakeVisionExtractor
from insurbank_ai.infrastructure.llm.gemini_vision import GeminiVisionExtractor
from insurbank_ai.infrastructure.llm.ollama_vision import OllamaVisionExtractor
from insurbank_ai.infrastructure.llm.prompts import load_prompt

GEMINI_RATE_LIMIT_RETRIES = 5
"""Free tier Gemini dễ chạm 429 khi chạy 300 tài liệu liên tục; các extractor khác không cần chờ."""
EXTRACTOR_CHOICES = ["gemini", "ollama", *(f"fake:{p.value}" for p in FakeProfile)]


async def _run_real(
    name: str, dataset: EvalDataset, settings: Settings, verifier: EInvoiceVerificationPort
) -> RunResult:
    """Dựng extractor thật, chạy, rồi đóng client HTTP (một client dùng chung: Gemini dùng URL tuyệt đối)."""
    prompt = load_prompt(settings.prompts_dir)
    async with httpx.AsyncClient(base_url=settings.ollama_base_url) as client:
        extractor: VisionExtractorPort
        if name == "gemini":
            extractor = GeminiVisionExtractor(
                client,
                api_key=settings.gemini_api_key,
                model=settings.gemini_model,
                prompt=prompt,
                timeout=settings.gemini_timeout_seconds,
                thinking=settings.gemini_thinking,
            )
            return await run(
                dataset, extractor, name, rate_limit_retries=GEMINI_RATE_LIMIT_RETRIES, verifier=verifier
            )
        ollama = OllamaVisionExtractor(
            client,
            model=settings.ollama_vision_model,
            digest=settings.ollama_vision_digest,
            prompt=prompt,
            timeout=settings.ollama_timeout_seconds,
            num_predict=settings.ollama_num_predict,
        )
        await ollama.check_ready()  # ném OllamaModelRejected nếu model có thinking hoặc sai digest
        if not ollama.ready:
            raise SystemExit(f"Ollama chưa sẵn sàng: kiểm tra {settings.ollama_base_url} đã kéo model chưa")
        return await run(dataset, ollama, name, verifier=verifier)


def main(argv: list[str] | None = None) -> int:
    use_utf8_console()
    parser = argparse.ArgumentParser(prog="python -m evals.ocr", description="Chấm điểm OCR hóa đơn")
    commands = parser.add_subparsers(dest="command", required=True)
    run_cmd = commands.add_parser("run", help="Chạy một extractor trên một bộ dữ liệu đã build")
    run_cmd.add_argument("--dataset", type=Path, required=True, help="Thư mục chứa manifest.jsonl")
    run_cmd.add_argument(
        "--extractor",
        required=True,
        choices=EXTRACTOR_CHOICES,
        help="gemini, ollama hoặc fake:<HỒ SƠ>",
    )
    run_cmd.add_argument("--limit", type=int, default=None, help="Chỉ chạy N tài liệu đầu (kiểm tra khói)")
    run_cmd.add_argument("--seed", type=int, default=0, help="Seed lỗi đọc của extractor giả")
    run_cmd.add_argument("--out", type=Path, default=None)
    args = parser.parse_args(argv)

    dataset = load_dataset(args.dataset)
    if args.limit is not None:
        dataset = replace(dataset, documents=dataset.documents[: args.limit])
    # Sổ đăng ký do bộ sinh ghi cạnh manifest; thiếu file thì mọi tra cứu là UNAVAILABLE.
    verifier = JsonEInvoiceRegistry(args.dataset / "einvoice_registry.json")
    if args.extractor.startswith("fake:"):
        profile = FakeProfile(args.extractor.removeprefix("fake:"))
        fake = FakeVisionExtractor(answers(dataset), profile, args.seed)
        result = asyncio.run(run(dataset, fake, fake.extractor_id, verifier=verifier))
    else:
        result = asyncio.run(_run_real(args.extractor, dataset, get_settings(), verifier))
    report = build_report(dataset, result, datetime.now(UTC))
    # ":" không hợp lệ trong tên thư mục trên Windows.
    out = args.out or args.dataset / "reports" / args.extractor.replace(":", "-")
    _, md_path = write_report(out, report, result)
    sys.stdout.write(f"{len(result.outcomes)} tài liệu, báo cáo: {md_path}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
