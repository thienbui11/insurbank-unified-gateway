"""Render PNG thật bằng Chromium và làm xấu ảnh. Chạy riêng: `uv run --group datagen pytest -m render`.

Import Playwright/Pillow/numpy nằm trong hàm test: lần chạy mặc định không cài nhóm `datagen`, mà
pytest vẫn import module này lúc thu thập trước khi lọc marker.
"""

import random
from io import BytesIO
from pathlib import Path

import pytest

from evals.datagen.build import MANIFEST, DatasetSet, build
from evals.datagen.spec import QualityProfile

pytestmark = pytest.mark.render

A4_WIDTH_PX = 1191  # 794 CSS px × device_scale_factor 1,5


@pytest.fixture(scope="module")
def rendered(tmp_path_factory: pytest.TempPathFactory) -> Path:
    return build(DatasetSet.GOLDEN, out=tmp_path_factory.mktemp("render"), render=True).directory


def test_clean_profile_keeps_page_size_and_marks_synthetic(rendered: Path) -> None:
    from PIL import Image

    with Image.open(rendered / "png" / "golden-H1.png") as image:
        assert image.width == A4_WIDTH_PX
        assert image.height >= 1684
        assert image.text["data_class"] == "SYNTHETIC"  # type: ignore[attr-defined]
        assert image.text["doc_id"] == "golden-H1"  # type: ignore[attr-defined]


def test_poor_profile_adds_margin_and_rotation(rendered: Path) -> None:
    from PIL import Image

    with Image.open(rendered / "png" / "golden-E1.png") as image:
        assert image.width > A4_WIDTH_PX * 1.12  # lề 6% hai bên + xoay 7° mở rộng khung
        assert image.text["data_class"] == "SYNTHETIC"  # type: ignore[attr-defined]


def test_manifest_hash_is_png_hash(rendered: Path) -> None:
    import hashlib
    import json

    for line in (rendered / MANIFEST).read_text(encoding="utf-8").splitlines():
        row = json.loads(line)
        png = (rendered / row["png"]).read_bytes()
        assert row["input"] == "png"
        assert row["input_sha256"] == hashlib.sha256(png).hexdigest()


def test_degrade_is_deterministic_for_same_rng(rendered: Path) -> None:
    from evals.datagen.degrade import degrade

    page = (rendered / "png" / "golden-H1.png").read_bytes()
    meta = {"data_class": "SYNTHETIC", "doc_id": "x"}
    first = degrade(page, QualityProfile.PHONE, random.Random(1), metadata=meta)
    second = degrade(page, QualityProfile.PHONE, random.Random(1), metadata=meta)
    assert first == second


def test_unknown_override_is_rejected() -> None:
    from evals.datagen.degrade import params_for

    with pytest.raises(AttributeError):
        params_for(QualityProfile.POOR, random.Random(0), {"rotate_degrees": 7.0})
    assert params_for(QualityProfile.POOR, random.Random(0), {"rotate_deg": 7}).rotate_deg == 7.0


def test_png_opens_as_valid_image(rendered: Path) -> None:
    from PIL import Image

    data = (rendered / "png" / "golden-M3.png").read_bytes()
    with Image.open(BytesIO(data)) as image:
        image.verify()
