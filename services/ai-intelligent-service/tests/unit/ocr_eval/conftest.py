"""Dựng tài liệu và kết quả chạy bằng tay từ đặc tả golden, để kiểm metric bằng số tính tay."""

from collections.abc import Callable
from pathlib import Path

import pytest

from evals.datagen import golden
from evals.datagen.spec import InvoiceSpec, QualityProfile
from evals.ocr.dataset import EvalDocument
from evals.ocr.runner import DocumentOutcome
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.invoice.validation import validate


@pytest.fixture(scope="session")
def specs() -> dict[str, InvoiceSpec]:
    return {spec.labels.case_id or spec.doc_id: spec for spec in golden.build_golden_specs()}


@pytest.fixture
def outcome(specs: dict[str, InvoiceSpec]) -> Callable[..., DocumentOutcome]:
    """`outcome("H1")`: đọc hoàn hảo; `outcome("H1", read=x)`: đọc ra x; `error="..."`: extractor lỗi."""

    def make(
        case: str,
        *,
        read: InvoiceExtraction | None = None,
        error: str | None = None,
        profile: QualityProfile | None = None,
    ) -> DocumentOutcome:
        spec = specs[case]
        document = EvalDocument(
            doc_id=spec.doc_id,
            case_id=case,
            input_path=Path(f"{case}.html"),
            input_sha256="0" * 64,
            quality_profile=profile or spec.labels.quality_profile,
            spec=spec,
        )
        if error is not None:
            return DocumentOutcome(document, None, error=error)
        extraction = spec.invoice if read is None else read
        return DocumentOutcome(document, extraction, validate(extraction))

    return make
