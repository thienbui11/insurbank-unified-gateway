"""Mô phỏng ảnh chụp bằng điện thoại (thiết kế OCR, mục 5.7). Module duy nhất được import PIL/numpy.

Thien chốt 05/12/2026: không in và chụp thật, mô phỏng bằng biến dạng phối cảnh, nền giấy và bóng đổ.
Điểm đo trên ảnh này **có thể cao hơn thực tế** (mục 6.4 của thiết kế).

Mọi tham số lấy từ RNG của từng hóa đơn; `overrides` ghi đè được (ca E1: `rotate_deg = 7`). Kết quả
luôn là PNG có tEXt `data_class=SYNTHETIC` và `doc_id`, kể cả hồ sơ `CLEAN`.
"""

import random
from collections.abc import Mapping
from dataclasses import dataclass, replace
from io import BytesIO
from typing import Final

import numpy as np
from numpy.typing import NDArray
from PIL import Image, ImageFilter
from PIL.PngImagePlugin import PngInfo

from evals.datagen.spec import QualityProfile

BACKGROUND: Final = (74, 66, 58)
"""Màu mặt bàn quanh tờ hóa đơn."""


@dataclass(frozen=True)
class DegradeParams:
    perspective: float = 0.0
    """Độ lệch tối đa của mỗi góc, tính theo phần chiều rộng (0,04 ≈ nghiêng 8°)."""
    rotate_deg: float = 0.0
    blur_radius: float = 0.0
    shadow_strength: float = 0.0
    jpeg_quality: int | None = None
    paper: bool = False


def params_for(profile: QualityProfile, rng: random.Random, overrides: Mapping[str, float]) -> DegradeParams:
    if profile is QualityProfile.CLEAN:
        params = DegradeParams()
    elif profile is QualityProfile.PHONE:
        params = DegradeParams(
            perspective=rng.uniform(0.01, 0.04),
            rotate_deg=rng.uniform(-2.0, 2.0),
            blur_radius=rng.uniform(0.0, 0.6),
            shadow_strength=rng.uniform(0.08, 0.2),
            jpeg_quality=rng.randint(70, 85),
            paper=True,
        )
    else:
        params = DegradeParams(
            perspective=rng.uniform(0.02, 0.06),
            rotate_deg=rng.choice((-1, 1)) * rng.uniform(4.0, 10.0),
            blur_radius=rng.uniform(1.2, 2.2),
            shadow_strength=rng.uniform(0.25, 0.45),
            jpeg_quality=rng.randint(40, 60),
            paper=True,
        )
    for name, value in overrides.items():
        current = getattr(params, name)  # tên lạ → AttributeError, không bỏ qua im lặng
        params = replace(params, **{name: type(current)(value)})
    return params


def degrade(
    png: bytes,
    profile: QualityProfile,
    rng: random.Random,
    *,
    overrides: Mapping[str, float] | None = None,
    metadata: Mapping[str, str],
) -> bytes:
    params = params_for(profile, rng, overrides or {})
    image = Image.open(BytesIO(png)).convert("RGB")
    if profile is not QualityProfile.CLEAN:
        np_rng = np.random.default_rng(rng.randrange(2**32))
        image = _photograph(image, params, np_rng)
    info = PngInfo()
    for key, value in sorted(metadata.items()):
        info.add_text(key, value)
    out = BytesIO()
    image.save(out, format="PNG", pnginfo=info)
    return out.getvalue()


def _photograph(image: Image.Image, params: DegradeParams, np_rng: np.random.Generator) -> Image.Image:
    pixels = np.asarray(image, dtype=np.float32) / 255.0
    if params.paper:
        pixels = pixels * _paper(pixels.shape[0], pixels.shape[1], np_rng)
    if params.shadow_strength:
        pixels = pixels * _shadow(pixels.shape[0], pixels.shape[1], params.shadow_strength, np_rng)[..., None]
    image = Image.fromarray((np.clip(pixels, 0.0, 1.0) * 255).astype(np.uint8))

    margin = int(image.width * 0.06)
    canvas = Image.new("RGB", (image.width + 2 * margin, image.height + 2 * margin), BACKGROUND)
    canvas.paste(image, (margin, margin))
    if params.perspective:
        canvas = _perspective(canvas, params.perspective, np_rng)
    if params.rotate_deg:
        canvas = canvas.rotate(
            params.rotate_deg, resample=Image.Resampling.BICUBIC, expand=True, fillcolor=BACKGROUND
        )
    if params.blur_radius:
        canvas = canvas.filter(ImageFilter.GaussianBlur(params.blur_radius))
    if params.jpeg_quality is not None:
        buffer = BytesIO()
        canvas.save(buffer, format="JPEG", quality=params.jpeg_quality)
        canvas = Image.open(BytesIO(buffer.getvalue())).convert("RGB")
    return canvas


def _paper(height: int, width: int, np_rng: np.random.Generator) -> NDArray[np.float32]:
    """Màu giấy ngà + vệt loang tần số thấp + hạt mịn, sinh tại chỗ (không dùng ảnh ngoài)."""
    base = np.array([0.975, 0.955, 0.905], dtype=np.float32) * np_rng.uniform(0.95, 1.0)
    coarse = np_rng.normal(0.0, 1.0, (height // 64 + 2, width // 64 + 2)).astype(np.float32)
    coarse_image = Image.fromarray(((coarse - coarse.min()) / (np.ptp(coarse) + 1e-6) * 255).astype(np.uint8))
    blotches = np.asarray(coarse_image.resize((width, height), Image.Resampling.BICUBIC), dtype=np.float32)
    blotches = (blotches / 255.0 - 0.5) * 0.05
    grain = np_rng.normal(0.0, 0.012, (height, width)).astype(np.float32)
    texture = 1.0 + blotches + grain
    return np.clip(texture[..., None] * base[None, None, :], 0.0, 1.0)


def _shadow(height: int, width: int, strength: float, np_rng: np.random.Generator) -> NDArray[np.float32]:
    """Bóng đổ: tối dần theo một hướng ngẫu nhiên, như tay hoặc điện thoại che bớt ánh sáng."""
    angle = np_rng.uniform(0.0, 2 * np.pi)
    ys, xs = np.mgrid[0:height, 0:width].astype(np.float32)
    ramp = (xs / width) * np.cos(angle) + (ys / height) * np.sin(angle)
    ramp = (ramp - ramp.min()) / (np.ptp(ramp) + 1e-6)
    smooth = ramp * ramp * (3 - 2 * ramp)
    shade: NDArray[np.float32] = (1.0 - strength * smooth).astype(np.float32)
    return shade


def _perspective(canvas: Image.Image, amount: float, np_rng: np.random.Generator) -> Image.Image:
    width, height = canvas.size
    corners = np.array([[0, 0], [width, 0], [width, height], [0, height]], dtype=np.float64)
    inward = np.array([[1, 1], [-1, 1], [-1, -1], [1, -1]], dtype=np.float64)
    shifted = corners + inward * np_rng.uniform(0.0, amount * width, (4, 2))
    coeffs = _perspective_coefficients(shifted, corners)
    return canvas.transform(
        (width, height), Image.Transform.PERSPECTIVE, coeffs, Image.Resampling.BICUBIC, fillcolor=BACKGROUND
    )


def _perspective_coefficients(
    output_quad: NDArray[np.float64], input_quad: NDArray[np.float64]
) -> tuple[float, ...]:
    """8 hệ số PIL: điểm (x, y) của ảnh ra lấy màu từ ((ax+by+c)/(gx+hy+1), (dx+ey+f)/(gx+hy+1))."""
    rows = []
    rhs = []
    for (x, y), (u, v) in zip(output_quad, input_quad, strict=True):
        rows.append([x, y, 1, 0, 0, 0, -u * x, -u * y])
        rows.append([0, 0, 0, x, y, 1, -v * x, -v * y])
        rhs += [u, v]
    solution = np.linalg.solve(np.array(rows, dtype=np.float64), np.array(rhs, dtype=np.float64))
    return tuple(float(value) for value in solution)
