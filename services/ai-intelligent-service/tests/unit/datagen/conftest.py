"""Fixture dùng chung cho test bộ sinh dữ liệu OCR (`evals/datagen`).

Test ở đây chạy mặc định nên chỉ được import phần không cần Playwright, Pillow hay numpy. Test cần trình
duyệt nằm trong `test_render_png.py` (marker `render`).
"""

import pytest

from evals.datagen import calibration, golden
from evals.datagen.spec import InvoiceSpec


@pytest.fixture(scope="session")
def golden_specs() -> list[InvoiceSpec]:
    return golden.build_golden_specs()


@pytest.fixture(scope="session")
def golden_by_case(golden_specs: list[InvoiceSpec]) -> dict[str, InvoiceSpec]:
    return {spec.labels.case_id or spec.doc_id: spec for spec in golden_specs}


@pytest.fixture(scope="session")
def calibration_specs() -> list[InvoiceSpec]:
    return calibration.generate(calibration.DEFAULT_SEED, calibration.DEFAULT_COUNT)
