"""Kiểm hợp đồng sự kiện Avro: bản đang sửa phải đọc được với bản trên `main` theo cả hai chiều (ADR-0019).

Chặt hơn mức FULL của Schema Registry: Registry chỉ so kiểu gốc nên cho qua việc đổi `scale` của số tiền, trong khi
consumer cũ sẽ đọc 500.000 thành 5.000. CI và hook `.claude/hooks/post_edit.py` dùng chung các luật ở đây.

Chạy: `make contracts-test`, hoặc `python contracts/check.py` ở trong repo. Mã thoát: 0 sạch, 1 có lỗi hợp đồng, 2 không
đọc được `main` để so.

Chỉ dùng thư viện chuẩn để hook và CI không phải cài gì. Không kiểm `default` sai kiểu: Avro Java từ chối khi sinh code.
"""

import json
import re
import subprocess
import sys
from pathlib import Path

EVENTS_DIR = "contracts/events"
NAMESPACE_RE = re.compile(r"com\.insurbank\.events\.v[1-9][0-9]*")
MONEY_NAME_RE = re.compile(r"^(amount|balance|premium|limit)$|[a-z](Amount|Balance|Premium|Limit)$")

# Topic đã ngừng hẳn, không còn ai gửi hay đọc: thêm tên file vào đây ở cùng PR xóa `.avsc`, tính từ EVENTS_DIR. VD
# "PremiumDue.avsc"
RETIRED: frozenset[str] = frozenset()


class BaselineError(Exception):
    """Không có bản trên `main` để so. Phải dừng: coi như hợp đồng mới thì mọi thay đổi đều được báo sạch."""


def _is_money_decimal(t: object) -> bool:
    if isinstance(t, list):
        return any(_is_money_decimal(x) for x in t if x != "null")
    return (
        isinstance(t, dict) and t.get("logicalType") == "decimal" and t.get("precision") == 19 and t.get("scale") == 2
    )


def _fields(schema: dict) -> dict[str, dict]:
    # Field thiếu `name` là sai cú pháp Avro, bước đọc schema bằng fastavro và Avro Java bắt
    return {f["name"]: f for f in schema.get("fields", []) if "name" in f}


def schema_errors(path: str, schema: dict) -> list[str]:
    """Luật của riêng một hợp đồng, không cần so với `main`."""
    not_a_record = f"{path}: schema sự kiện phải là record."
    if not isinstance(schema, dict):
        return [not_a_record]
    errors: list[str] = []
    if schema.get("type") != "record":
        errors.append(not_a_record)
    if not NAMESPACE_RE.fullmatch(str(schema.get("namespace"))):
        errors.append(f"{path}: namespace phải là com.insurbank.events.v1, hoặc .v2 cho bản phá vỡ (ADR-0004).")
    fields = _fields(schema)
    for required in ("eventId", "occurredAt"):
        if required not in fields:
            errors.append(f"{path}: thiếu field bắt buộc `{required}` (eventId = outbox_event.id cho inbox).")
    for name, field in fields.items():
        if MONEY_NAME_RE.search(name) and not _is_money_decimal(field.get("type")):
            errors.append(f"{path}: field tiền `{name}` phải là bytes decimal(19,2) (G3).")
    return errors


def compatibility_errors(path: str, old: dict, new: dict) -> list[str]:
    """Thay đổi từ `old` (trên `main`) sang `new` làm consumer cũ hoặc mới đọc sai.

    So `type` bằng đúng nội dung JSON, gồm cả `logicalType`, `precision`, `scale`: chặt hơn mức cần thiết với vài thay đổi
    vô hại, đổi lại không có thay đổi kiểu nào lọt qua.
    """
    errors: list[str] = []
    for key in ("name", "namespace"):
        if old.get(key) != new.get(key):
            errors.append(
                f"{path}: đổi {key} của record từ `{old.get(key)}` thành `{new.get(key)}`, consumer không khớp được "
                "kiểu. Tạo schema và topic .v2."
            )
    old_fields, new_fields = _fields(old), _fields(new)
    for name, field in new_fields.items():
        if name not in old_fields:
            if "default" not in field:
                errors.append(
                    f"{path}: field mới `{name}` phải có `default`, nếu không consumer mới không đọc được message cũ. "
                    'VD: "type": ["null", ...], "default": null.'
                )
        elif field.get("type") != old_fields[name].get("type"):
            errors.append(
                f"{path}: đổi kiểu field `{name}` (gồm logicalType, precision, scale) làm bên nhận đọc sai. "
                "Thêm field mới có default, hoặc tạo schema và topic .v2."
            )
        elif "default" in old_fields[name] and "default" not in field:
            errors.append(
                f"{path}: không bỏ `default` của field `{name}`, message cũ còn trong topic có thể thiếu field này."
            )
    for name, field in old_fields.items():
        if name not in new_fields and "default" not in field:
            errors.append(
                f"{path}: không xóa hay đổi tên field bắt buộc `{name}`, consumer cũ không đọc được message mới. "
                "Giữ field, hoặc tạo schema và topic .v2."
            )
    if not errors:
        errors = _order_errors(path, list(old_fields), list(new_fields))
    return errors


def _order_errors(path: str, old: list[str], new: list[str]) -> list[str]:
    """Chỉ thêm và chỉ bỏ field ở cuối.

    Consumer ghép field theo tên, nhưng Avro Java ghi giá trị theo vị trí. Producer ghi bằng schema mới nhất trên Registry
    (`use.latest.version: true`) mà gặp field lệch chỗ thì không gửi được, hoặc gửi sai giá trị mà không có lỗi (ADR-0019).
    Hai service nay ghi bằng schema của chính nó (ADR-0020). Luật này là lớp chặn thứ hai, cho image build trước ADR-0020
    hoặc khi có người bật lại `use.latest.version: true`.
    """
    for before, after in zip(old, new, strict=False):
        if before != after:
            return [
                f"{path}: từ field `{before}` trở đi lệch chỗ so với main (chỗ đó giờ là `{after}`), producer nào ghi bằng "
                "schema mới nhất trên Registry sẽ ghi sai field. Chỉ thêm và chỉ bỏ field ở cuối."
            ]
    return []


def _git(root: Path, *args: str) -> str:
    result = subprocess.run(["git", *args], cwd=root, capture_output=True, encoding="utf-8", check=False)
    if result.returncode != 0:
        raise BaselineError(result.stderr.strip())
    return result.stdout


def _read_main(root: Path, ref: str) -> dict[str, dict]:
    paths = [p for p in _git(root, "ls-tree", "-r", "--name-only", ref, EVENTS_DIR).splitlines() if p.endswith(".avsc")]
    if not paths:
        raise BaselineError(f"{ref} không có file .avsc nào trong {EVENTS_DIR}.")
    return {path: json.loads(_git(root, "show", f"{ref}:{path}")) for path in paths}


def check_repo(root: Path, ref: str = "origin/main") -> list[str]:
    """So mọi hợp đồng trong thư mục làm việc (kể cả chưa commit) với bản ở `ref`."""
    on_main = _read_main(root, ref)
    errors: list[str] = []
    current = {f.relative_to(root).as_posix(): f for f in sorted((root / EVENTS_DIR).rglob("*.avsc"))}
    for path, file in current.items():
        try:
            schema = json.loads(file.read_text(encoding="utf-8"))
        except json.JSONDecodeError as e:
            errors.append(f"{path}: JSON không hợp lệ: {e}")
            continue
        found = schema_errors(path, schema)
        if path in on_main and isinstance(schema, dict):
            found += compatibility_errors(path, on_main[path], schema)
        errors += found
    for path in on_main:
        if path not in current and path.removeprefix(f"{EVENTS_DIR}/") not in RETIRED:
            errors.append(
                f"{path}: có trên {ref} nhưng không có ở đây. Nhánh cũ thì merge main rồi chạy lại. Ngừng hẳn topic thì "
                "thêm tên file vào RETIRED trong contracts/check.py."
            )
    return errors


def main() -> int:
    # Console Windows mặc định cp1252, in tiếng Việt sẽ văng lỗi
    sys.stdout.reconfigure(encoding="utf-8")
    try:
        root = Path(_git(Path.cwd(), "rev-parse", "--show-toplevel").strip())
        errors = check_repo(root)
    except BaselineError as e:
        print(f"Không so được với origin/main, chạy `git fetch origin main` rồi thử lại: {e}")
        return 2
    for error in errors:
        print(error)
    if not errors:
        count = sum(1 for _ in (root / EVENTS_DIR).rglob("*.avsc"))
        print(f"{count} hợp đồng sự kiện tương thích hai chiều với origin/main.")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
