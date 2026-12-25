"""Kiểm hợp đồng sự kiện Avro: bản đang sửa phải đọc được với bản trên `main` theo cả hai chiều (ADR-0019).

Chặt hơn mức FULL của Schema Registry: Registry chỉ so kiểu gốc nên cho qua việc đổi `scale` của số tiền, trong khi
consumer cũ sẽ đọc 500.000 thành 5.000. CI và hook `.claude/hooks/post_edit.py` dùng chung các luật ở đây.

Chỉ dùng thư viện chuẩn để hook và CI không phải cài gì. Không kiểm `default` sai kiểu: Avro Java từ chối khi sinh code.
"""

import re

NAMESPACE = "com.insurbank.events.v1"
MONEY_NAME_RE = re.compile(r"^(amount|balance|premium|limit)$|[a-z](Amount|Balance|Premium|Limit)$")


def _is_money_decimal(t: object) -> bool:
    if isinstance(t, list):
        return any(_is_money_decimal(x) for x in t if x != "null")
    return (
        isinstance(t, dict) and t.get("logicalType") == "decimal" and t.get("precision") == 19 and t.get("scale") == 2
    )


def _fields(schema: dict) -> dict[str, dict]:
    return {f["name"]: f for f in schema.get("fields", [])}


def schema_errors(path: str, schema: dict) -> list[str]:
    """Luật của riêng một hợp đồng, không cần so với `main`."""
    errors: list[str] = []
    if schema.get("type") != "record":
        errors.append(f"{path}: schema sự kiện phải là record.")
    if schema.get("namespace") != NAMESPACE:
        errors.append(f"{path}: namespace phải là {NAMESPACE} (ADR-0004).")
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
    return errors
