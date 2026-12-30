"""API OCR với repository giả trong bộ nhớ (không DB, không model thật, không JWT thật).

Chủ sở hữu được thay bằng dependency override đọc header test `X-Test-Sub`; xác thực JWT thật được
kiểm riêng ở `test_auth.py`.
"""

import asyncio
import hashlib
import json
import struct
import zlib
from collections.abc import Iterator
from dataclasses import fields
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any, cast
from uuid import UUID, uuid4

import pytest
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient

from insurbank_ai.api.v1.auth import current_owner
from insurbank_ai.api.v1.ocr import get_job_repository, get_submit_job
from insurbank_ai.api.v1.schemas import OcrJobOut
from insurbank_ai.application.ocr.codec import invoice_from_dict
from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ocr.process_job import ProcessOcrJob
from insurbank_ai.application.ocr.submit_job import SubmitOcrJob
from insurbank_ai.application.ports.ocr_jobs import (
    MAX_ATTEMPTS,
    ClaimedJob,
    CompletedJob,
    ExtractorAudit,
    JobStatus,
    JobView,
    NewJob,
    Owner,
)
from insurbank_ai.core.config import Settings
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, LineItem
from insurbank_ai.infrastructure.einvoice.json_registry import JsonEInvoiceRegistry
from insurbank_ai.infrastructure.fakes.fake_vision_extractor import FakeVisionExtractor
from insurbank_ai.main import create_app

_GOLDEN = Path(__file__).parents[5] / "mock-data" / "claims" / "invoices"
_NOW = datetime(2026, 12, 11, 8, 0, tzinfo=UTC)
_PROBLEM_BASE = "https://insurbank.dev/problems/"


def _chunk(kind: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))


def _png(seed: bytes = b"") -> bytes:
    ihdr = struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0)
    label = _chunk(b"tEXt", b"data_class\x00SYNTHETIC")
    extra = _chunk(b"tEXt", b"seed\x00" + seed) if seed else b""
    idat = _chunk(b"IDAT", zlib.compress(b"\x00\x00\x00\x00"))
    return b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", ihdr) + label + extra + idat + _chunk(b"IEND", b"")


class InMemoryJobs:
    """Đủ hành vi của `OcrJobRepository` cho API và một lần `run_once`: chống trùng, chủ sở hữu, lease."""

    def __init__(self) -> None:
        self.rows: dict[UUID, dict[str, Any]] = {}

    def _view(self, row: dict[str, Any]) -> JobView:
        return JobView(
            id=row["id"],
            status=row["status"],
            created_at=row["created_at"],
            completed_at=row.get("completed_at"),
            failure_reason=row.get("failure_reason"),
            result=row.get("result"),
            extractor=row.get("extractor"),
            purged_at=row.get("purged_at"),
            data_class=row["data_class"],
        )

    async def submit(self, job: NewJob) -> JobView:
        for row in self.rows.values():
            same = (row["owner"], row["invoice_type"], row["sha"]) == (
                job.owner,
                job.invoice_type,
                job.image_sha256,
            )
            if same and row["status"] is not JobStatus.FAILED and row.get("purged_at") is None:
                return self._view(row)
        row = {
            "id": uuid4(),
            "owner": job.owner,
            "invoice_type": job.invoice_type,
            "sha": job.image_sha256,
            "image": job.image,
            "data_class": job.data_class,
            "status": JobStatus.PENDING,
            "attempts": 0,
            "created_at": _NOW,
        }
        self.rows[row["id"]] = row
        return self._view(row)

    async def get(self, job_id: UUID, owner: Owner) -> JobView | None:
        row = self.rows.get(job_id)
        return None if row is None or row["owner"] != owner else self._view(row)

    async def claim(self, lease: timedelta) -> ClaimedJob | None:
        for row in self.rows.values():
            if row["status"] is JobStatus.PENDING and row["attempts"] < MAX_ATTEMPTS:
                row.update(status=JobStatus.PROCESSING, attempts=row["attempts"] + 1, lease=uuid4())
                return ClaimedJob(
                    row["id"],
                    row["lease"],
                    row["attempts"],
                    row["invoice_type"],
                    row["image"],
                    row["data_class"],
                )
        return None

    async def complete(self, job: ClaimedJob, done: CompletedJob) -> bool:
        row = self.rows[job.id]
        row.update(
            status=JobStatus.SUCCEEDED,
            completed_at=_NOW,
            image=None,
            # Giống JSONB: đi qua JSON thật, nên số thực/Decimal lọt vào sẽ lộ ra ở test.
            result=json.loads(json.dumps(done.result)),
            extractor={
                "extractor_id": done.extractor_id,
                "model": done.model,
                "model_digest": done.model_digest,
                "prompt_version": done.prompt_version,
                "fallback_reason": done.fallback_reason,
            },
        )
        return True

    async def fail(
        self,
        job: ClaimedJob,
        reason: str,
        raw_output: str | None = None,
        extractor: ExtractorAudit | None = None,
    ) -> bool:
        self.rows[job.id].update(status=JobStatus.FAILED, failure_reason=reason, completed_at=_NOW)
        if extractor is not None:
            self.rows[job.id]["extractor"] = {
                "extractor_id": extractor.extractor_id,
                "model": extractor.model,
                "model_digest": extractor.model_digest,
                "prompt_version": extractor.prompt_version,
                "fallback_reason": extractor.fallback_reason,
            }
        return True

    async def release(self, job: ClaimedJob, retry_after: timedelta) -> bool:
        self.rows[job.id].update(status=JobStatus.PENDING)
        return True

    async def expire_exhausted(self) -> int:
        return 0

    async def purge(self, older_than: timedelta) -> int:
        return 0


def _owner_from_test_header(request: Request) -> Owner:
    return Owner(client_id="claim-service", subject=request.headers.get("X-Test-Sub", "user-a"))


def _app(repo: InMemoryJobs, max_bytes: int = 1024) -> FastAPI:
    app = create_app(Settings())
    app.dependency_overrides[current_owner] = _owner_from_test_header
    app.dependency_overrides[get_submit_job] = lambda: SubmitOcrJob(repo, max_bytes)
    app.dependency_overrides[get_job_repository] = lambda: repo
    return app


def _post(client: TestClient, image: bytes, invoice_type: str = "GARAGE", sub: str = "user-a") -> Any:
    return client.post(
        "/v1/ocr/invoices",
        files={"image": ("invoice.png", image, "image/png")},
        data={"invoiceType": invoice_type},
        headers={"X-Test-Sub": sub},
    )


def _assert_problem(response: Any, status: int, code: str) -> None:
    assert response.status_code == status
    assert response.headers["content-type"].startswith("application/problem+json")
    body = response.json()
    assert body["type"] == _PROBLEM_BASE + code
    assert body["status"] == status
    assert body["code"] == code.upper().replace("-", "_")
    assert "Traceback" not in response.text


def test_post_returns_202_with_location_and_retry_after() -> None:
    client = TestClient(_app(InMemoryJobs()))

    response = _post(client, _png())

    assert response.status_code == 202
    body = response.json()
    assert body["status"] == "PENDING"
    assert response.headers["Location"] == f"/v1/ocr/jobs/{body['jobId']}"
    assert response.headers["Retry-After"] == "5"
    assert response.headers["X-Correlation-Id"]


def test_resubmit_returns_same_job_id() -> None:
    client = TestClient(_app(InMemoryJobs()))

    first = _post(client, _png())
    second = _post(client, _png())
    other_image = _post(client, _png(b"2"))

    assert second.status_code == 202
    assert second.json()["jobId"] == first.json()["jobId"]
    assert other_image.json()["jobId"] != first.json()["jobId"]


def test_get_other_owner_is_404_problem() -> None:
    client = TestClient(_app(InMemoryJobs()))
    job_id = _post(client, _png(), sub="user-a").json()["jobId"]

    assert client.get(f"/v1/ocr/jobs/{job_id}", headers={"X-Test-Sub": "user-a"}).status_code == 200
    other = client.get(f"/v1/ocr/jobs/{job_id}", headers={"X-Test-Sub": "user-b"})
    missing = client.get(f"/v1/ocr/jobs/{uuid4()}", headers={"X-Test-Sub": "user-a"})
    malformed = client.get("/v1/ocr/jobs/not-a-uuid", headers={"X-Test-Sub": "user-a"})

    for response in (other, missing, malformed):
        _assert_problem(response, 404, "ocr-job-not-found")
    # Cùng một câu trả lời: không phân biệt được "của người khác" với "không tồn tại".
    assert other.json()["detail"] == missing.json()["detail"]


def test_413_415_422_are_problem_details_with_insurbank_type() -> None:
    client = TestClient(_app(InMemoryJobs(), max_bytes=1024))

    _assert_problem(_post(client, _png() + b"\x00" * 2048), 413, "ocr-image-too-large")
    _assert_problem(_post(client, b"GIF89a not an invoice"), 415, "ocr-unsupported-media-type")
    _assert_problem(_post(client, _png(), invoice_type="CAR_WASH"), 422, "ocr-invalid-invoice-type")
    missing_type = client.post("/v1/ocr/invoices", files={"image": ("a.png", _png(), "image/png")})
    _assert_problem(missing_type, 422, "ocr-invalid-invoice-type")
    missing_image = client.post("/v1/ocr/invoices", data={"invoiceType": "GARAGE"})
    _assert_problem(missing_image, 422, "invalid-request")


def test_declared_body_far_over_limit_is_413_before_reading() -> None:
    client = TestClient(_app(InMemoryJobs(), max_bytes=1024))

    response = client.post(
        "/v1/ocr/invoices",
        content=b"x" * 200_000,
        headers={"Content-Type": "multipart/form-data; boundary=b"},
    )

    _assert_problem(response, 413, "ocr-image-too-large")


def test_chunked_upload_without_content_length_is_411() -> None:
    client = TestClient(_app(InMemoryJobs(), max_bytes=1024))

    def chunks() -> Iterator[bytes]:
        # Body là generator nên httpx gửi `Transfer-Encoding: chunked`, không có Content-Length.
        # Nếu có Content-Length, 200 KB sẽ ra 413 chứ không phải 411.
        yield b"--b\r\n"
        yield b"x" * 200_000

    response = client.post(
        "/v1/ocr/invoices",
        content=chunks(),
        headers={"Content-Type": "multipart/form-data; boundary=b"},
    )

    _assert_problem(response, 411, "ocr-length-required")


def test_malformed_multipart_is_400_problem() -> None:
    client = TestClient(_app(InMemoryJobs()))

    response = client.post(
        "/v1/ocr/invoices",
        content=b"not multipart at all",
        headers={"Content-Type": "multipart/form-data"},  # thiếu boundary
    )

    _assert_problem(response, 400, "bad-request")


def _process(repo: InMemoryJobs, image: bytes, golden: str, **printed: Any) -> None:
    """Chạy worker một lượt trên hóa đơn mẫu; `printed` thay vài trường như thể chúng in khác trên ảnh."""
    spec = json.loads((_GOLDEN / f"{golden}.json").read_text(encoding="utf-8"))["invoice"] | printed
    extractor = FakeVisionExtractor({hashlib.sha256(image).hexdigest(): invoice_from_dict(spec)})
    process = ProcessOcrJob(
        repo,
        extractor,
        JsonEInvoiceRegistry(None),
        (),
        lease=timedelta(minutes=5),
        backoff=(timedelta(seconds=30), timedelta(seconds=120)),
    )
    assert asyncio.run(process.run_once()) is True


def test_money_serialized_as_decimal_strings() -> None:
    repo = InMemoryJobs()
    client = TestClient(_app(repo))
    image = _png()
    job_id = _post(client, image).json()["jobId"]

    _process(repo, image, "M1")
    response = client.get(f"/v1/ocr/jobs/{job_id}")

    assert response.status_code == 200
    body = response.json()
    assert body["status"] == "SUCCEEDED"
    extraction = body["result"]["extraction"]
    assert extraction["total_amount"] == "16300000"
    for line in extraction["line_items"]:
        assert isinstance(line["amount"], str)
    # Không có bảng độ tin cậy khớp: map toàn null, không phải số bịa.
    assert set(body["result"]["field_confidence"].values()) == {None}
    assert body["result"]["confidence_table"] is None
    # Sổ HĐĐT không có: UNAVAILABLE không bao giờ được coi là hợp lệ.
    assert body["result"]["verification"]["status"] == "UNAVAILABLE"
    assert body["result"]["review_required"] is True
    assert body["extractor"]["provider"] == "fake:PERFECT"
    assert body["completedAt"] is not None


def test_result_never_carries_buyer_citizen_id() -> None:
    """NĐ 70/2025 đưa CCCD người mua lên hóa đơn. Không bên gọi nào cần nên nó không ra khỏi service."""
    citizen_id = "099912345678"
    repo = InMemoryJobs()
    client = TestClient(_app(repo))
    image = _png()
    job_id = UUID(_post(client, image).json()["jobId"])
    _process(
        repo,
        image,
        "H1",
        buyer_citizen_id=citizen_id,
        buyer_name=f"Trần Thị Bưởi, CCCD {citizen_id}",
        diagnosis_or_damage=f"J18.9 Viêm phổi, bệnh nhân {citizen_id}",
        free_text_notes=f"Người mua {citizen_id}. Tạm ứng 5.000.000 đồng ngày 03/11/2026.",
        line_items=[{"description": f"Giường bệnh, BN {citizen_id}", "amount": "1200000000"}],
    )

    response = client.get(f"/v1/ocr/jobs/{job_id}")

    assert citizen_id in json.dumps(repo.rows[job_id]["result"], ensure_ascii=False)  # model có đọc thấy
    assert citizen_id not in response.text
    extraction = response.json()["result"]["extraction"]
    assert "buyer_citizen_id" not in extraction
    assert extraction["buyer_name"] == "Trần Thị Bưởi, CCCD [ID_NUMBER]"
    assert extraction["diagnosis_or_damage"] == "J18.9 Viêm phổi, bệnh nhân [ID_NUMBER]"
    assert extraction["line_items"][0]["description"] == "Giường bệnh, BN [ID_NUMBER]"
    assert extraction["line_items"][0]["amount"] == "1200000000"
    # Số tiền và ngày trong ghi chú vẫn còn: người duyệt cần đọc chúng
    assert extraction["free_text_notes"] == "Người mua [ID_NUMBER]. Tạm ứng 5.000.000 đồng ngày 03/11/2026."


def test_every_text_field_is_masked_unless_listed() -> None:
    """Trường mới của hóa đơn mặc định bị che; muốn trả nguyên văn thì khai báo ở đây và ở schema."""
    as_printed = {
        "invoice_type", "invoice_symbol", "invoice_no", "lookup_code", "tax_authority_code",
        "seller_tax_code", "issue_date", "service_start", "service_end",
        "subtotal", "vat_amount", "total_amount", "currency",
        "quantity", "unit_price", "amount", "vat_rate",
    }  # fmt: skip
    citizen_id = "099912345678"
    head = {f.name: citizen_id for f in fields(InvoiceExtraction) if f.name != "line_items"}
    line = {f.name: citizen_id for f in fields(LineItem)}
    stored = {
        "extraction": {**head, "line_items": [line]},
        "findings": [],
        "verification": {"status": "UNAVAILABLE", "mismatched_fields": []},
        "field_confidence": {},
        "confidence_table": None,
        "review_required": True,
        "review_reasons": [],
    }
    view = JobView(
        id=uuid4(), status=JobStatus.SUCCEEDED, created_at=_NOW, completed_at=_NOW, failure_reason=None,
        purged_at=None, result=stored, extractor=None, data_class=DataClass.SYNTHETIC,
    )  # fmt: skip

    out = OcrJobOut.from_view(view).result

    assert out is not None
    public_line = cast(list[dict[str, Any]], out.extraction["line_items"])[0]
    public = {k: v for k, v in out.extraction.items() if k != "line_items"} | public_line
    assert {name for name, value in public.items() if value == citizen_id} == as_printed
    assert (head | line).keys() - public.keys() == {"buyer_citizen_id"}


def test_masking_keeps_invoice_identity_and_large_amounts() -> None:
    """Policy băm mã số thuế, ký hiệu, số hóa đơn để chống chi trùng: che nhầm là mất chốt đó (ADR-0017)."""
    repo = InMemoryJobs()
    client = TestClient(_app(repo))
    image = _png()
    job_id = _post(client, image).json()["jobId"]
    household_tax_code = "099912345678"  # MST hộ kinh doanh là số định danh của chủ hộ
    _process(
        repo,
        image,
        "H1",
        seller_tax_code=household_tax_code,
        invoice_no="123456789",
        total_amount="1200000000",
    )

    extraction = client.get(f"/v1/ocr/jobs/{job_id}").json()["result"]["extraction"]

    assert extraction["seller_tax_code"] == household_tax_code
    assert extraction["invoice_no"] == "123456789"
    assert extraction["total_amount"] == "1200000000"


def test_purged_job_returns_null_result_with_purged_at() -> None:
    repo = InMemoryJobs()
    client = TestClient(_app(repo))
    image = _png()
    job_id = UUID(_post(client, image).json()["jobId"])
    _process(repo, image, "M1")
    purged_at = _NOW + timedelta(days=8)
    repo.rows[job_id].update(result=None, purged_at=purged_at)

    body = client.get(f"/v1/ocr/jobs/{job_id}").json()

    assert body["status"] == "SUCCEEDED"
    assert body["result"] is None
    assert datetime.fromisoformat(body["purgedAt"]) == purged_at
    assert body["extractor"]["provider"] == "fake:PERFECT"  # metadata kiểm toán vẫn còn


def test_health_needs_no_auth() -> None:
    client = TestClient(create_app(Settings()))

    response = client.get("/health")

    assert response.status_code == 200
    assert response.json()["status"] == "UP"


def test_unknown_route_is_problem() -> None:
    client = TestClient(create_app(Settings()))

    _assert_problem(client.get("/v1/nope"), 404, "not-found")


def test_unexpected_error_is_500_problem_without_details() -> None:
    class _Broken(InMemoryJobs):
        async def get(self, job_id: UUID, owner: Owner) -> JobView | None:
            raise RuntimeError("SELECT * FROM ocr_job WHERE secret")

    client = TestClient(_app(_Broken()))

    response = client.get(f"/v1/ocr/jobs/{uuid4()}", headers={"X-Correlation-Id": "abc-123"})

    _assert_problem(response, 500, "internal-error")
    assert "SELECT" not in response.text
    assert response.json()["correlationId"] == "abc-123"
    assert response.headers["X-Correlation-Id"] == "abc-123"


def test_unsafe_correlation_id_is_replaced() -> None:
    client = TestClient(create_app(Settings()))

    response = client.get("/health", headers={"X-Correlation-Id": "bad id\twith tab"})

    assert response.headers["X-Correlation-Id"] != "bad id\twith tab"


def test_lifespan_with_fake_provider_starts_and_stops(monkeypatch: pytest.MonkeyPatch) -> None:
    # Giữ cấu hình log của pytest; repository trong bộ nhớ (engine dựng lười, không kết nối DB).
    monkeypatch.setattr("insurbank_ai.main.configure_logging", lambda: None)
    monkeypatch.setattr("insurbank_ai.main.PostgresOcrJobRepository", lambda *args: InMemoryJobs())
    app = create_app(Settings())

    with TestClient(app) as client:
        assert client.get("/health").status_code == 200
        assert isinstance(app.state.submit_ocr_job, SubmitOcrJob)
        assert isinstance(app.state.ocr_job_repository, InMemoryJobs)


def test_job_view_fields_round_trip_for_failed_job() -> None:
    repo = InMemoryJobs()
    client = TestClient(_app(repo))
    job_id = UUID(_post(client, _png()).json()["jobId"])
    row = repo.rows[job_id]
    row.update(status=JobStatus.FAILED, failure_reason="EXTRACTION_UNPARSEABLE", completed_at=_NOW)

    body = client.get(f"/v1/ocr/jobs/{job_id}").json()

    assert (body["status"], body["failureReason"], body["result"], body["extractor"]) == (
        "FAILED",
        "EXTRACTION_UNPARSEABLE",
        None,
        None,
    )
