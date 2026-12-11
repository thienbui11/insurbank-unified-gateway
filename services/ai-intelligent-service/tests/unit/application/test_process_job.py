"""ProcessOcrJob với repository, extractor và bộ tra cứu giả trong bộ nhớ."""

import json
import logging
import re
from datetime import date, timedelta
from decimal import Decimal
from pathlib import Path
from uuid import uuid4

import pytest

from insurbank_ai.application.ocr.codec import invoice_from_dict
from insurbank_ai.application.ocr.confidence_table import Cell, ConfidenceTable
from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ocr.process_job import ProcessOcrJob
from insurbank_ai.application.ports.ocr_jobs import ClaimedJob, CompletedJob, ExtractorAudit, JobView
from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
)
from insurbank_ai.domain.invoice.confidence import CONFIDENCE_FIELDS
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType, LineItem
from insurbank_ai.domain.invoice.verification import FieldMismatch, VerificationResult, VerificationStatus

_MONEY = re.compile(r"^\d{1,17}(\.\d{1,2})?$")
_GOLDEN = Path(__file__).parents[5] / "mock-data" / "claims" / "invoices" / "E1.json"
_BACKOFF = (timedelta(seconds=30), timedelta(seconds=120))


def _golden() -> InvoiceExtraction:
    return invoice_from_dict(json.loads(_GOLDEN.read_text(encoding="utf-8"))["invoice"])


def _job(attempts: int = 1) -> ClaimedJob:
    return ClaimedJob(uuid4(), uuid4(), attempts, InvoiceType.HOSPITAL, b"img", DataClass.SYNTHETIC)


class _Repo:
    def __init__(self, job: ClaimedJob | None, *, written: bool = True) -> None:
        self.job = job
        self.written = written
        self.completed: list[CompletedJob] = []
        self.failed: list[tuple[str, str | None]] = []
        self.failed_audit: list[ExtractorAudit | None] = []
        self.released: list[timedelta] = []

    async def claim(self, lease: timedelta) -> ClaimedJob | None:
        job, self.job = self.job, None
        return job

    async def complete(self, job: ClaimedJob, done: CompletedJob) -> bool:
        self.completed.append(done)
        return self.written

    async def fail(
        self,
        job: ClaimedJob,
        reason: str,
        raw_output: str | None = None,
        extractor: ExtractorAudit | None = None,
    ) -> bool:
        self.failed.append((reason, raw_output))
        self.failed_audit.append(extractor)
        return self.written

    async def release(self, job: ClaimedJob, retry_after: timedelta) -> bool:
        self.released.append(retry_after)
        return self.written

    async def submit(self, job: object) -> JobView:  # pragma: no cover - không dùng
        raise NotImplementedError


class _Extractor:
    def __init__(self, outcome: ExtractionResult | Exception) -> None:
        self.outcome = outcome

    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        if isinstance(self.outcome, Exception):
            raise self.outcome
        return self.outcome


class _Verifier:
    def __init__(self, result: VerificationResult) -> None:
        self.result = result

    async def verify(self, extraction: InvoiceExtraction) -> VerificationResult:
        return self.result


def _extraction_result(extraction: InvoiceExtraction | None = None) -> ExtractionResult:
    return ExtractionResult(
        extraction=extraction or _golden(),
        extractor_id="gemini",
        raw_output='{"raw": true}',
        model_version="gemini-x",
        prompt_version="invoice.v1",
        model_digest=None,
        fallback_reason="RATE_LIMITED",
    )


def _use_case(
    repo: _Repo,
    extractor: _Extractor,
    verification: VerificationResult | None = None,
    tables: tuple[ConfidenceTable, ...] = (),
) -> ProcessOcrJob:
    verifier = _Verifier(verification or VerificationResult(VerificationStatus.VERIFIED))
    return ProcessOcrJob(
        repo,  # type: ignore[arg-type]
        extractor,  # type: ignore[arg-type]
        verifier,  # type: ignore[arg-type]
        tables,
        timedelta(minutes=2),
        _BACKOFF,
    )


async def test_no_job_returns_false() -> None:
    repo = _Repo(None)
    assert await _use_case(repo, _Extractor(_extraction_result())).run_once() is False


async def test_success_writes_result_with_findings_verification_and_null_confidence_without_table() -> None:
    repo = _Repo(_job())
    assert await _use_case(repo, _Extractor(_extraction_result())).run_once() is True

    done = repo.completed[0]
    result = done.result
    assert result["findings"] == []
    assert result["verification"] == {"status": "VERIFIED", "mismatched_fields": []}
    assert result["field_confidence"] == dict.fromkeys(CONFIDENCE_FIELDS)
    assert result["confidence_table"] is None
    assert result["review_required"] is False
    assert result["review_reasons"] == []
    # Dấu vết kiểm toán nằm ở CompletedJob, không nằm trong result.
    assert (done.extractor_id, done.model, done.model_digest) == ("gemini", "gemini-x", None)
    assert (done.prompt_version, done.fallback_reason, done.raw_output) == (
        "invoice.v1",
        "RATE_LIMITED",
        '{"raw": true}',
    )


async def test_matching_table_fills_field_confidence() -> None:
    table = ConfidenceTable(
        "t1",
        "gemini-x",
        None,
        "invoice.v1",
        "ds1",
        date(2026, 12, 1),
        0.02,
        {},
        {f: Cell(48, 47) for f in CONFIDENCE_FIELDS},
    )
    repo = _Repo(_job())
    await _use_case(repo, _Extractor(_extraction_result()), tables=(table,)).run_once()
    result = repo.completed[0].result
    assert result["confidence_table"] == "t1"
    assert all(isinstance(v, float) for v in result["field_confidence"].values())  # type: ignore[attr-defined]


async def test_review_required_when_any_finding() -> None:
    mismatch = VerificationResult(
        VerificationStatus.MISMATCH, (FieldMismatch("total_amount", "1000", "2000"),), "khác"
    )
    broken = InvoiceExtraction(invoice_type=InvoiceType.HOSPITAL)  # thiếu mọi trường bắt buộc
    repo = _Repo(_job())
    await _use_case(repo, _Extractor(_extraction_result(broken)), mismatch).run_once()

    result = repo.completed[0].result
    codes = [f["code"] for f in result["findings"]]  # type: ignore[attr-defined,union-attr]
    assert "MISSING_REQUIRED_FIELD" in codes
    assert "EINVOICE_MISMATCH" in codes
    assert result["review_required"] is True
    assert {"MISSING_REQUIRED_FIELD", "EINVOICE_MISMATCH"} <= set(result["review_reasons"])  # type: ignore[arg-type]
    assert result["verification"] == {"status": "MISMATCH", "mismatched_fields": ["total_amount"]}
    finding = result["findings"][-1]  # type: ignore[index]
    assert set(finding) == {"code", "field", "expected", "actual"}  # type: ignore[arg-type]


async def test_einvoice_unavailable_alone_requires_review() -> None:
    repo = _Repo(_job())
    await _use_case(
        repo, _Extractor(_extraction_result()), VerificationResult(VerificationStatus.UNAVAILABLE)
    ).run_once()
    result = repo.completed[0].result
    assert result["review_required"] is True
    assert result["review_reasons"] == ["EINVOICE_UNAVAILABLE"]


async def test_money_fields_are_decimal_strings_and_result_is_plain_json() -> None:
    extraction = InvoiceExtraction(
        invoice_type=InvoiceType.HOSPITAL,
        subtotal=Decimal("1000"),
        vat_amount=Decimal("0"),
        total_amount=Decimal("1234.5"),
        issue_date=date(2026, 1, 2),
        line_items=(
            LineItem(
                description="x", quantity=Decimal("2"), unit_price=Decimal("500"), amount=Decimal("1000.50")
            ),
        ),
    )
    repo = _Repo(_job())
    await _use_case(repo, _Extractor(_extraction_result(extraction))).run_once()
    result = repo.completed[0].result

    body = result["extraction"]
    assert isinstance(body, dict)
    for name in ("subtotal", "vat_amount", "total_amount"):
        assert isinstance(body[name], str)
        assert _MONEY.match(body[name]), name
    line = body["line_items"][0]
    assert line["unit_price"] == "500"
    assert line["amount"] == "1000.50" or line["amount"] == "1000.5"
    assert all(_MONEY.match(line[k]) for k in ("unit_price", "amount"))
    assert body["issue_date"] == "2026-01-02"

    # Cây JSON thuần: dumps không cần default, và round-trip giữ nguyên.
    assert json.loads(json.dumps(result)) == result
    _assert_plain(result)


def _assert_plain(node: object) -> None:
    if isinstance(node, dict):
        assert type(node) is dict
        for k, v in node.items():
            assert isinstance(k, str)
            _assert_plain(v)
    elif isinstance(node, list):
        assert type(node) is list
        for v in node:
            _assert_plain(v)
    else:
        assert node is None or type(node) in (str, int, bool, float)


async def test_unparseable_fails_without_retry() -> None:
    repo = _Repo(_job())
    use_case = _use_case(repo, _Extractor(ExtractionUnparseable("hỏng", "rác {")))
    assert await use_case.run_once() is True
    assert repo.failed == [("EXTRACTION_UNPARSEABLE", "rác {")]
    assert repo.released == []
    assert repo.completed == []


async def test_unparseable_without_extractor_metadata_fails_with_no_audit() -> None:
    repo = _Repo(_job())
    await _use_case(repo, _Extractor(ExtractionUnparseable("hỏng", "rác {"))).run_once()
    assert repo.failed_audit == [None]


async def test_unparseable_records_extractor_audit_of_failed_read() -> None:
    error = ExtractionUnparseable(
        "hỏng",
        "rác {",
        extractor_id="ollama",
        model_version="qwen3-vl:8b-instruct",
        prompt_version="v1",
        model_digest="abc",
        fallback_reason="GEMINI_RATE_LIMITED",
    )
    repo = _Repo(_job())
    await _use_case(repo, _Extractor(error)).run_once()

    assert repo.failed == [("EXTRACTION_UNPARSEABLE", "rác {")]
    assert repo.failed_audit == [
        ExtractorAudit("ollama", "qwen3-vl:8b-instruct", "abc", "v1", "GEMINI_RATE_LIMITED")
    ]


async def test_unavailable_releases_with_backoff_30s_then_120s() -> None:
    err = ExtractorUnavailable(UnavailableReason.RATE_LIMITED, "429")
    for attempts, expected in ((1, 30), (2, 120), (3, 120)):
        repo = _Repo(_job(attempts))
        await _use_case(repo, _Extractor(err)).run_once()
        assert repo.released == [timedelta(seconds=expected)]
        assert repo.failed == [] and repo.completed == []


async def test_unavailable_logs_warning_with_reason_and_attempt_only(
    caplog: pytest.LogCaptureFixture,
) -> None:
    job = _job(2)
    repo = _Repo(job)
    error = ExtractorUnavailable(UnavailableReason.CONNECTION, "secret-detail ConnectError host=ollama")
    with caplog.at_level(logging.WARNING):
        await _use_case(repo, _Extractor(error)).run_once()

    warnings = [r.getMessage() for r in caplog.records if r.levelno == logging.WARNING]
    assert len(warnings) == 1
    assert str(job.id) in warnings[0]
    assert "CONNECTION" in warnings[0]
    assert "lần nhận 2" in warnings[0]
    assert "secret-detail" not in warnings[0]


async def test_lost_lease_result_is_discarded_and_logged(caplog: pytest.LogCaptureFixture) -> None:
    job = _job()
    repo = _Repo(job, written=False)
    with caplog.at_level(logging.WARNING):
        assert await _use_case(repo, _Extractor(_extraction_result())).run_once() is True
    warnings = [r for r in caplog.records if r.levelno == logging.WARNING]
    assert len(warnings) == 1
    assert str(job.id) in warnings[0].getMessage()
    assert "gemini" not in warnings[0].getMessage()


async def test_lost_lease_on_fail_and_release_also_logged(caplog: pytest.LogCaptureFixture) -> None:
    for error in (
        ExtractionUnparseable("x", "y"),
        ExtractorUnavailable(UnavailableReason.TIMEOUT, "t"),
    ):
        repo = _Repo(_job(), written=False)
        caplog.clear()
        with caplog.at_level(logging.WARNING):
            assert await _use_case(repo, _Extractor(error)).run_once() is True
        assert sum("mất hạn giữ" in r.getMessage() for r in caplog.records) == 1


async def test_unexpected_error_is_logged_and_job_released(caplog: pytest.LogCaptureFixture) -> None:
    job = _job(2)
    repo = _Repo(job)
    with caplog.at_level(logging.ERROR):
        assert await _use_case(repo, _Extractor(RuntimeError("secret-invoice-content"))).run_once() is True
    assert repo.released == [timedelta(seconds=120)]
    text = " ".join(r.getMessage() for r in caplog.records)
    assert str(job.id) in text
    assert "RuntimeError" in text
    assert "secret-invoice-content" not in text
    assert all(r.exc_info is None for r in caplog.records)


async def test_unexpected_error_on_last_attempt_fails_as_processing_error() -> None:
    repo = _Repo(_job(3))
    assert await _use_case(repo, _Extractor(RuntimeError("bug"))).run_once() is True
    assert repo.failed == [("PROCESSING_ERROR", None)]
    assert repo.failed_audit == [None]
    assert repo.released == []


async def test_unavailable_on_last_attempt_still_goes_through_release() -> None:
    repo = _Repo(_job(3))
    err = ExtractorUnavailable(UnavailableReason.TIMEOUT, "t")
    await _use_case(repo, _Extractor(err)).run_once()
    # repository tự chuyển FAILED / EXTRACTORS_UNAVAILABLE ở lần nhận cuối
    assert repo.released == [timedelta(seconds=120)]
    assert repo.failed == []


async def test_unexpected_error_on_last_attempt_and_fail_error_does_not_raise() -> None:
    class _BrokenRepo(_Repo):
        async def fail(
            self,
            job: ClaimedJob,
            reason: str,
            raw_output: str | None = None,
            extractor: ExtractorAudit | None = None,
        ) -> bool:
            raise ConnectionError("db down")

    repo = _BrokenRepo(_job(3))
    assert await _use_case(repo, _Extractor(RuntimeError("boom"))).run_once() is True


async def test_unexpected_error_and_release_failure_does_not_raise() -> None:
    class _BrokenRepo(_Repo):
        async def release(self, job: ClaimedJob, retry_after: timedelta) -> bool:
            raise ConnectionError("db down")

    repo = _BrokenRepo(_job())
    assert await _use_case(repo, _Extractor(RuntimeError("boom"))).run_once() is True


def test_empty_backoff_rejected() -> None:
    with pytest.raises(ValueError):
        ProcessOcrJob(_Repo(None), None, None, (), timedelta(minutes=1), ())  # type: ignore[arg-type]


async def test_claim_error_is_logged_and_returns_false(caplog: pytest.LogCaptureFixture) -> None:
    class _ClaimFails(_Repo):
        async def claim(self, lease: timedelta) -> ClaimedJob | None:
            raise ConnectionError("password=hunter2")

    with caplog.at_level(logging.ERROR):
        assert await _use_case(_ClaimFails(None), _Extractor(_extraction_result())).run_once() is False
    text = " ".join(r.getMessage() for r in caplog.records)
    assert "ConnectionError" in text
    assert "hunter2" not in text
    assert all(r.exc_info is None for r in caplog.records)


def _with_line(**kwargs: Decimal) -> InvoiceExtraction:
    return InvoiceExtraction(
        invoice_type=InvoiceType.HOSPITAL, line_items=(LineItem(description="x", **kwargs),)
    )


@pytest.mark.parametrize(
    ("extraction", "field"),
    [
        (_with_line(amount=Decimal("-1")), "line_items.amount"),
        (_with_line(unit_price=Decimal("1.234")), "line_items.unit_price"),
        (_with_line(amount=Decimal("Infinity")), "line_items.amount"),
        (_with_line(quantity=Decimal("Infinity")), "line_items.quantity"),
        (InvoiceExtraction(invoice_type=InvoiceType.HOSPITAL, total_amount=Decimal("NaN")), "total_amount"),
        (InvoiceExtraction(invoice_type=InvoiceType.HOSPITAL, subtotal=Decimal("-0.01")), "subtotal"),
        (InvoiceExtraction(invoice_type=InvoiceType.HOSPITAL, vat_amount=Decimal(10**17)), "vat_amount"),
    ],
)
async def test_invalid_amount_fails_without_retry(
    extraction: InvoiceExtraction, field: str, caplog: pytest.LogCaptureFixture
) -> None:
    job = _job()
    repo = _Repo(job)
    with caplog.at_level(logging.WARNING):
        assert await _use_case(repo, _Extractor(_extraction_result(extraction))).run_once() is True
    assert repo.failed == [("EXTRACTION_UNPARSEABLE", '{"raw": true}')]
    assert repo.failed_audit == [ExtractorAudit("gemini", "gemini-x", None, "invoice.v1", "RATE_LIMITED")]
    assert repo.released == [] and repo.completed == []
    text = " ".join(r.getMessage() for r in caplog.records)
    assert str(job.id) in text and field in text
    assert "1.234" not in text


async def test_seventeen_digits_and_two_decimals_passes_with_conforming_strings() -> None:
    extraction = InvoiceExtraction(
        invoice_type=InvoiceType.HOSPITAL,
        subtotal=Decimal("99999999999999999.99"),
        vat_amount=Decimal("1.500"),
        total_amount=Decimal("1E+3"),
        line_items=(LineItem(unit_price=Decimal("0.10"), amount=Decimal("12345678901234567")),),
    )
    repo = _Repo(_job())
    await _use_case(repo, _Extractor(_extraction_result(extraction))).run_once()
    body = repo.completed[0].result["extraction"]
    assert isinstance(body, dict)
    assert body["subtotal"] == "99999999999999999.99"
    assert body["vat_amount"] == "1.5"
    assert body["total_amount"] == "1000"
    line = body["line_items"][0]
    assert (line["unit_price"], line["amount"]) == ("0.1", "12345678901234567")
    for value in (
        body["subtotal"],
        body["vat_amount"],
        body["total_amount"],
        line["unit_price"],
        line["amount"],
    ):
        assert _MONEY.match(value)
