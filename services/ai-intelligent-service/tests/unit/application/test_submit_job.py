"""SubmitOcrJob: kiểm kích thước và magic bytes, không tin content_type."""

import hashlib
import struct
import zlib
from datetime import UTC, datetime
from uuid import uuid4

import pytest

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ocr.submit_job import ImageTooLarge, SubmitOcrJob, UnsupportedImageType
from insurbank_ai.application.ports.ocr_jobs import JobStatus, JobView, NewJob, Owner
from insurbank_ai.domain.invoice.extraction import InvoiceType

PNG = b"\x89PNG\r\n\x1a\n" + b"x" * 32
JPEG = b"\xff\xd8\xff\xe0" + b"x" * 32
OWNER = Owner("client-a", "user-1")


class _Repo:
    def __init__(self) -> None:
        self.submitted: list[NewJob] = []

    async def submit(self, job: NewJob) -> JobView:
        self.submitted.append(job)
        return JobView(
            uuid4(), JobStatus.PENDING, datetime.now(UTC), None, None, None, None, None, job.data_class
        )


async def test_png_magic_bytes_checked_not_content_type() -> None:
    repo = _Repo()
    submit = SubmitOcrJob(repo, 5_000_000)  # type: ignore[arg-type]

    view = await submit(OWNER, InvoiceType.HOSPITAL, PNG, "text/plain")  # content_type sai vẫn qua
    assert view.status is JobStatus.PENDING
    job = repo.submitted[0]
    assert job.image_sha256 == hashlib.sha256(PNG).hexdigest()
    assert job.data_class is DataClass.UNMARKED
    assert job.owner == OWNER

    await submit(OWNER, InvoiceType.GARAGE, JPEG, "image/png")  # JPEG khai là PNG vẫn qua
    assert len(repo.submitted) == 2

    with pytest.raises(UnsupportedImageType):  # khai image/png nhưng nội dung là PDF
        await submit(OWNER, InvoiceType.HOSPITAL, b"%PDF-1.7 " + b"x" * 32, "image/png")
    assert len(repo.submitted) == 2


async def test_image_over_5mb_rejected() -> None:
    repo = _Repo()
    submit = SubmitOcrJob(repo, 5 * 1024 * 1024)  # type: ignore[arg-type]

    await submit(OWNER, InvoiceType.HOSPITAL, PNG + b"0" * (5 * 1024 * 1024 - len(PNG)), "image/png")
    with pytest.raises(ImageTooLarge):
        await submit(OWNER, InvoiceType.HOSPITAL, PNG + b"0" * (5 * 1024 * 1024), "image/png")
    assert len(repo.submitted) == 1


async def test_size_checked_before_magic_bytes() -> None:
    submit = SubmitOcrJob(_Repo(), 10)  # type: ignore[arg-type]
    with pytest.raises(ImageTooLarge):
        await submit(OWNER, InvoiceType.HOSPITAL, b"not-an-image-at-all", "image/png")


def _labelled_png(label: bytes) -> bytes:
    def chunk(kind: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    return b"\x89PNG\r\n\x1a\n" + chunk(b"tEXt", b"data_class\x00" + label) + chunk(b"IEND", b"")


async def test_synthetic_label_in_png_sets_data_class_synthetic() -> None:
    repo = _Repo()
    submit = SubmitOcrJob(repo, 5_000_000)  # type: ignore[arg-type]
    await submit(OWNER, InvoiceType.HOSPITAL, _labelled_png(b"SYNTHETIC"), "image/png")
    await submit(OWNER, InvoiceType.HOSPITAL, PNG, "image/png")
    assert [j.data_class for j in repo.submitted] == [DataClass.SYNTHETIC, DataClass.UNMARKED]
