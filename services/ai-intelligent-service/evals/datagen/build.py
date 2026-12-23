"""Dựng một bộ dữ liệu: đặc tả → HTML → (PNG + biến dạng) → manifest + registry HĐĐT.

Thư mục ra: `<out>/<dataset_version>/<set>/` với `specs/`, `html/`, `png/` (nếu render), `fonts/`,
`manifest.jsonl`, `einvoice_registry.json`, `dataset.json`.

`input_sha256` trong manifest là hash của chính thứ extractor sẽ nhận: PNG nếu render, byte HTML nếu
`render=False`. Extractor giả tra theo hash này, nên một code chạy được cho cả hai chế độ.
"""

import hashlib
import json
import random
import shutil
from collections.abc import Sequence
from dataclasses import dataclass
from enum import StrEnum
from pathlib import Path
from typing import Final

from evals.datagen import calibration, golden
from evals.datagen.fixtures import MOCK_DATA
from evals.datagen.registry import build_registry
from evals.datagen.render_html import FONTS_DIR, HtmlRenderer
from evals.datagen.spec import GENERATOR_VERSION, InvoiceSpec, check_spec, dump_spec, load_spec

DEFAULT_OUT: Final = MOCK_DATA / "claims" / "generated"
MANIFEST: Final = "manifest.jsonl"


class DatasetSet(StrEnum):
    GOLDEN = "golden"
    CALIBRATION = "calibration"
    DEMO = "demo"


@dataclass(frozen=True)
class BuildResult:
    directory: Path
    dataset_version: str
    documents: int
    rendered: bool


def dataset_version(seed: int) -> str:
    return f"gen{GENERATOR_VERSION}-seed{seed}"


def load_specs(dataset: DatasetSet, seed: int, count: int) -> list[InvoiceSpec]:
    if dataset is DatasetSet.GOLDEN:
        specs = [load_spec(golden.spec_path(case_id)) for case_id in golden.CASE_ORDER]
    elif dataset is DatasetSet.DEMO:
        specs = golden.build_demo_specs()
    else:
        specs = calibration.generate(seed, count)
    invalid = {spec.doc_id: errors for spec in specs if (errors := check_spec(spec))}
    if invalid:
        raise ValueError(f"Đặc tả không hợp lệ: {invalid}")
    return specs


def build(
    dataset: DatasetSet,
    *,
    seed: int = calibration.DEFAULT_SEED,
    count: int = calibration.DEFAULT_COUNT,
    out: Path = DEFAULT_OUT,
    render: bool = True,
) -> BuildResult:
    version = dataset_version(seed)
    directory = out / version / dataset.value
    _prepare(directory, render=render)
    specs = load_specs(dataset, seed, count)
    html_renderer = HtmlRenderer(font_dir_url="../fonts")

    rows = []
    html_paths = []
    for spec in specs:
        (directory / "specs" / f"{spec.doc_id}.json").write_text(
            dump_spec(spec), encoding="utf-8", newline="\n"
        )
        html_path = directory / "html" / f"{spec.doc_id}.html"
        html_path.write_text(html_renderer.render(spec), encoding="utf-8", newline="\n")
        html_paths.append(html_path)

    inputs = (
        _render_inputs(specs, html_paths, directory, seed) if render else [p.read_bytes() for p in html_paths]
    )
    for spec, data in zip(specs, inputs, strict=True):
        rows.append(_manifest_row(spec, dataset, data, rendered=render))

    (directory / MANIFEST).write_text(
        "".join(json.dumps(row, ensure_ascii=False, sort_keys=True) + "\n" for row in rows),
        encoding="utf-8",
        newline="\n",
    )
    _write_json(directory / "einvoice_registry.json", {"entries": build_registry(specs)})
    _write_json(
        directory / "dataset.json",
        {
            "dataset_version": version,
            "set": dataset.value,
            "seed": seed,
            "documents": len(specs),
            "rendered": render,
            "generator_version": GENERATOR_VERSION,
            "data_class": "SYNTHETIC",
        },
    )
    return BuildResult(directory, version, len(specs), render)


def _prepare(directory: Path, *, render: bool) -> None:
    """Ghi đè sạch một lần build cũ; từ chối xóa thư mục không phải bộ dữ liệu."""
    if directory.exists():
        if not (directory / MANIFEST).exists() and any(directory.iterdir()):
            raise FileExistsError(f"{directory} có dữ liệu nhưng không phải bộ dữ liệu đã build, không xóa")
        shutil.rmtree(directory)
    for name in ("specs", "html", "fonts", *(("png",) if render else ())):
        (directory / name).mkdir(parents=True)
    for font in sorted(FONTS_DIR.iterdir()):
        shutil.copyfile(font, directory / "fonts" / font.name)


def _render_inputs(
    specs: Sequence[InvoiceSpec], html_paths: Sequence[Path], directory: Path, seed: int
) -> list[bytes]:
    # Import muộn: chế độ --no-render không cần Playwright, Pillow hay numpy.
    from evals.datagen.degrade import degrade
    from evals.datagen.render_png import PngRenderer

    images = []
    with PngRenderer() as renderer:
        for spec, html_path in zip(specs, html_paths, strict=True):
            png = degrade(
                renderer.render(html_path),
                spec.labels.quality_profile,
                random.Random(f"degrade:{seed}:{spec.doc_id}"),
                overrides=spec.labels.degrade_overrides,
                metadata={"data_class": spec.data_class, "doc_id": spec.doc_id},
            )
            (directory / "png" / f"{spec.doc_id}.png").write_bytes(png)
            images.append(png)
    return images


def _manifest_row(
    spec: InvoiceSpec, dataset: DatasetSet, data: bytes, *, rendered: bool
) -> dict[str, object]:
    return {
        "doc_id": spec.doc_id,
        "set": dataset.value,
        "case_id": spec.labels.case_id,
        "invoice_type": spec.invoice.invoice_type.value,
        "spec": f"specs/{spec.doc_id}.json",
        "html": f"html/{spec.doc_id}.html",
        "png": f"png/{spec.doc_id}.png" if rendered else None,
        "input": "png" if rendered else "html",
        "input_sha256": hashlib.sha256(data).hexdigest(),
        "quality_profile": spec.labels.quality_profile.value,
        "tampering": [kind.value for kind in spec.labels.kinds],
        "expected_findings": [code.value for code in spec.labels.expected_findings],
        "data_class": spec.data_class,
    }


def _write_json(path: Path, data: object) -> None:
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2, sort_keys=True) + "\n", encoding="utf-8")
