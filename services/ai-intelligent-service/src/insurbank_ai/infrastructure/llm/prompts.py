"""Nạp prompt có version từ `prompts/<tên>.v<N>.md` (thiết kế OCR, mục 5.4).

Mỗi file có front matter `version` và `status`. Chỉ file `status: active` được dùng; trong số đó lấy
N lớn nhất. Version đi kèm kết quả thẩm định để truy vết được AI đã đọc bằng prompt nào.
"""

import re
from dataclasses import dataclass
from pathlib import Path
from typing import Final

_FRONT_MATTER: Final = re.compile(r"\A---\n(.*?)\n---\n", re.DOTALL)


@dataclass(frozen=True)
class Prompt:
    name: str
    version: str
    text: str


def load_prompt(prompts_dir: Path, name: str = "ocr_invoice") -> Prompt:
    """Chọn file `<name>.v<N>.md` có N lớn nhất và front matter `status: active`.

    Raises:
        LookupError: không có file nào đang `active`.
    """
    pattern = re.compile(rf"{re.escape(name)}\.v(\d+)\.md")
    candidates: list[tuple[int, Path, str]] = []
    for path in prompts_dir.glob(f"{name}.v*.md"):
        matched = pattern.fullmatch(path.name)
        if matched is None:
            continue
        content = path.read_text(encoding="utf-8").replace("\r\n", "\n")
        header = _FRONT_MATTER.match(content)
        if header is None:
            continue
        meta = _parse_meta(header.group(1))
        if meta.get("status") == "active":
            candidates.append((int(matched.group(1)), path, content[header.end() :].strip()))
    if not candidates:
        raise LookupError(f"Không có prompt '{name}' nào ở trạng thái active trong {prompts_dir}")
    number, _, text = max(candidates, key=lambda item: item[0])
    return Prompt(name=name, version=f"v{number}", text=text)


def _parse_meta(block: str) -> dict[str, str]:
    meta: dict[str, str] = {}
    for line in block.splitlines():
        key, separator, value = line.partition(":")
        if separator:
            meta[key.strip()] = value.strip()
    return meta
