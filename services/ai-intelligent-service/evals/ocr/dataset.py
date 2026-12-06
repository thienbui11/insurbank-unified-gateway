"""Đọc bộ dữ liệu đã build: `dataset.json`, `manifest.jsonl` và các đặc tả."""

import json
from dataclasses import dataclass
from pathlib import Path

from evals.datagen.spec import InvoiceSpec, QualityProfile, load_spec
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction


@dataclass(frozen=True)
class EvalDocument:
    doc_id: str
    case_id: str | None
    input_path: Path
    input_sha256: str
    quality_profile: QualityProfile
    spec: InvoiceSpec

    @property
    def truth(self) -> InvoiceExtraction:
        return self.spec.invoice


@dataclass(frozen=True)
class EvalDataset:
    directory: Path
    dataset_version: str
    set_name: str
    rendered: bool
    documents: tuple[EvalDocument, ...]


def load_dataset(directory: Path) -> EvalDataset:
    meta = json.loads((directory / "dataset.json").read_text(encoding="utf-8"))
    documents = []
    for line in (directory / "manifest.jsonl").read_text(encoding="utf-8").splitlines():
        row = json.loads(line)
        spec = load_spec(directory / row["spec"])
        if spec.doc_id != row["doc_id"]:
            raise ValueError(f"Manifest ghi {row['doc_id']} nhưng đặc tả là {spec.doc_id}")
        documents.append(
            EvalDocument(
                doc_id=row["doc_id"],
                case_id=row["case_id"],
                input_path=directory / row[row["input"]],
                input_sha256=row["input_sha256"],
                quality_profile=QualityProfile(row["quality_profile"]),
                spec=spec,
            )
        )
    return EvalDataset(
        directory=directory,
        dataset_version=meta["dataset_version"],
        set_name=meta["set"],
        rendered=meta["rendered"],
        documents=tuple(documents),
    )


def answers(dataset: EvalDataset) -> dict[str, InvoiceExtraction]:
    """Bảng `sha256 đầu vào → đáp án` cho extractor giả."""
    return {doc.input_sha256: doc.truth for doc in dataset.documents}
