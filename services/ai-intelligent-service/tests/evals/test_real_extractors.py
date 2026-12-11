"""Chạy golden 12 với model thật (marker `evals`, không chạy mặc định).

    VISION_PROVIDER=gemini uv run pytest -m evals tests/evals      # cần GEMINI_API_KEY
    VISION_PROVIDER=ollama uv run pytest -m evals tests/evals      # cần Ollama đang chạy và đã kéo model

Chỉ khẳng định không có lỗi extractor (hạ tầng, prompt, parse); độ chính xác xem trong báo cáo, không
phải điều kiện đạt/trượt, vì model thay đổi theo thời gian.
"""

import pytest

from evals.datagen.build import DatasetSet, build
from evals.ocr.__main__ import _run_real
from evals.ocr.dataset import load_dataset
from insurbank_ai.core.config import VisionProvider, get_settings
from insurbank_ai.infrastructure.einvoice.json_registry import JsonEInvoiceRegistry

pytestmark = pytest.mark.evals


async def test_golden_cases_have_no_extractor_errors(tmp_path_factory: pytest.TempPathFactory) -> None:
    settings = get_settings()
    if settings.vision_provider not in (VisionProvider.GEMINI, VisionProvider.OLLAMA):
        pytest.skip("Đặt VISION_PROVIDER=gemini hoặc ollama để chạy với model thật")
    out = tmp_path_factory.mktemp("golden")
    dataset = load_dataset(build(DatasetSet.GOLDEN, out=out, render=True).directory)

    verifier = JsonEInvoiceRegistry(dataset.directory / "einvoice_registry.json")

    result = await _run_real(settings.vision_provider.value, dataset, settings, verifier)

    errors = [(o.document.doc_id, o.error) for o in result.outcomes if o.error is not None]
    assert errors == []
