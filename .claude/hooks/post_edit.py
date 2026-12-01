"""PostToolUse (Edit/Write/MultiEdit): kiểm tra nhanh file vừa sửa, < 5 giây.

- Python (AI Service): ruff format + ruff check --fix trên đúng file đó.
- Java: quét nhanh các vi phạm quy ước (double cho tiền, framework trong domain, ...).
- Flyway SQL: tên file, trùng version, quy ước G2-G5.
- Avro .avsc: JSON hợp lệ, tiền là decimal(19,2), tương thích BACKWARD so với main.
- JSON / YAML: cú pháp.

Ghi service bị sửa vào .claude/state/dirty-targets.txt để hook Stop build + test.
Exit 2 = đưa danh sách lỗi cho Claude sửa ngay.
"""

from __future__ import annotations

import json
import re
from pathlib import Path, PurePosixPath

from _common import (
    AVRO_CONSUMERS,
    PROJECT_DIR,
    PY_SERVICE,
    block,
    file_on_main,
    load_dirty,
    read_input,
    rel_path,
    run,
    save_dirty,
    tail,
    target_of,
)

AVRO_NAMESPACE = "com.insurbank.events.v1"
MONEY_NAME_RE = re.compile(r"^(amount|balance|premium|limit)$|[a-z](Amount|Balance|Premium|Limit)$")


# ---------------------------------------------------------------- Java
JAVA_RULES = [
    (
        re.compile(r"\b(double|float|Double|Float)\s+(\w*(Amount|Balance|Premium|Fee)|amount|balance|premium|fee)\b"),
        "Tiền phải là BigDecimal, không dùng double/float (ADR-0008, G3).",
    ),
    (re.compile(r"System\.(out|err)\.print|\.printStackTrace\(\)"), "Dùng SLF4J logger, không in ra console."),
    (
        re.compile(r"new\s+BigDecimal\(\s*\d+\.\d+\s*\)"),
        'new BigDecimal(double literal) sai số: dùng new BigDecimal("...").',
    ),
    (
        re.compile(r"UUID\.randomUUID\(\)"),
        "Khóa chính là UUIDv7 sinh ở app (G2): dùng generator UUIDv7 chung, không randomUUID().",
    ),
]
DOMAIN_FORBIDDEN_IMPORT = re.compile(
    r"^import\s+(static\s+)?(org\.springframework|jakarta\.persistence|org\.hibernate|org\.apache\.kafka|"
    r"com\.fasterxml\.jackson|lombok)\.",
    re.MULTILINE,
)


def check_java(rel: str, text: str) -> list[str]:
    errors: list[str] = []
    is_test = "/src/test/" in rel
    if not is_test:
        for pattern, reason in JAVA_RULES:
            for m in pattern.finditer(text):
                line = text.count("\n", 0, m.start()) + 1
                errors.append(f"{rel}:{line}: {reason}")
    if "/domain/" in rel and not is_test:
        for m in DOMAIN_FORBIDDEN_IMPORT.finditer(text):
            line = text.count("\n", 0, m.start()) + 1
            errors.append(f"{rel}:{line}: domain phải là Java thuần, không import framework ({m.group(0).strip()}).")
    if re.search(r"/adapter/in/|/domain/", rel) and "@Transactional" in text and not is_test:
        errors.append(f"{rel}: @Transactional chỉ đặt ở application service (ranh giới use case).")
    if is_test and re.search(
        r"@([\w.]+\.)?(Testcontainers|ServiceConnection)\b|PostgreSQLContainer|KafkaContainer", text
    ):
        if not PurePosixPath(rel).stem.endswith("IT"):
            errors.append(
                f"{rel}: test dùng Docker/Testcontainers phải đặt tên *IT (chạy bằng failsafe ở `mvn verify`)."
            )
    return errors


# ---------------------------------------------------------------- Python
PY_DOMAIN_FORBIDDEN = re.compile(
    r"^\s*(from|import)\s+(fastapi|pydantic|langchain\w*|sqlalchemy|confluent_kafka|httpx|asyncpg)\b", re.MULTILINE
)


def check_python(rel: str, path: Path) -> list[str]:
    svc_dir = PROJECT_DIR / "services" / PY_SERVICE
    inner = path.relative_to(svc_dir).as_posix()
    errors: list[str] = []
    run(["uv", "run", "--frozen", "ruff", "format", inner], cwd=svc_dir, timeout=60)
    code, out = run(["uv", "run", "--frozen", "ruff", "check", "--fix", inner], cwd=svc_dir, timeout=60)
    if code == 127:
        return errors  # chưa cài uv: bỏ qua, hook Stop sẽ báo
    if code != 0:
        errors.append(f"ruff check {rel}:\n{tail(out, 40)}")
    if "/domain/" in rel:
        text = path.read_text(encoding="utf-8")
        for m in PY_DOMAIN_FORBIDDEN.finditer(text):
            line = text.count("\n", 0, m.start()) + 1
            errors.append(f"{rel}:{line}: domain chỉ dùng dataclass thuần, không import framework/LLM.")
    return errors


# ---------------------------------------------------------------- Flyway SQL
MIGRATION_DIR_RE = re.compile(r"^(services/[^/]+)/src/main/resources/db/migration(?:-local)?/")
MIGRATION_NAME_RE = re.compile(r"^V(\d+)__[a-z0-9_]+\.sql$")
SQL_RULES = [
    (
        re.compile(r"\bCREATE\s+TYPE\b[^;]*\bAS\s+ENUM\b", re.IGNORECASE),
        "Không dùng PostgreSQL ENUM: VARCHAR + CHECK (G5).",
    ),
    (
        re.compile(r"\b\w*(amount|balance|premium)\s+(REAL|DOUBLE\s+PRECISION|FLOAT\w*|MONEY)\b", re.IGNORECASE),
        "Tiền là NUMERIC(19,2) + currency CHAR(3) (G3).",
    ),
    (
        re.compile(r"\bTIMESTAMP\b(?!\s*(\(\d\)\s*)?WITH\s+TIME\s+ZONE)", re.IGNORECASE),
        "Thời điểm dùng TIMESTAMPTZ (UTC), không TIMESTAMP không múi giờ (G4).",
    ),
    (re.compile(r"\b(BIG)?SERIAL\b", re.IGNORECASE), "Khóa chính là UUID (UUIDv7 sinh ở app, G2), không SERIAL."),
]


def check_migration(rel: str, text: str) -> list[str]:
    errors: list[str] = []
    name = PurePosixPath(rel).name
    m = MIGRATION_NAME_RE.match(name)
    if not m:
        errors.append(f"{rel}: tên migration phải dạng V<số>__mo_ta_snake_case.sql.")
    else:
        svc = MIGRATION_DIR_RE.match(rel).group(1)  # type: ignore[union-attr]
        version = int(m.group(1))
        for d in ("db/migration", "db/migration-local"):
            for other in (PROJECT_DIR / svc / "src/main/resources" / d).glob("V*__*.sql"):
                om = MIGRATION_NAME_RE.match(other.name)
                if om and int(om.group(1)) == version and other.name != name:
                    errors.append(f"{rel}: trùng version V{version} với {d}/{other.name}.")
    stripped = re.sub(r"--[^\n]*", "", text)  # bỏ comment để tránh báo nhầm
    for pattern, reason in SQL_RULES:
        for mm in pattern.finditer(stripped):
            line = stripped.count("\n", 0, mm.start()) + 1
            errors.append(f"{rel}:{line}: {reason}")
    return errors


# ---------------------------------------------------------------- Avro
def _is_money_decimal(t: object) -> bool:
    if isinstance(t, list):
        return any(_is_money_decimal(x) for x in t if x != "null")
    return (
        isinstance(t, dict) and t.get("logicalType") == "decimal" and t.get("precision") == 19 and t.get("scale") == 2
    )


def check_avro(rel: str, text: str) -> list[str]:
    try:
        schema = json.loads(text)
    except json.JSONDecodeError as e:
        return [f"{rel}: JSON không hợp lệ: {e}"]
    errors: list[str] = []
    if schema.get("type") != "record":
        errors.append(f"{rel}: schema sự kiện phải là record.")
    if schema.get("namespace") != AVRO_NAMESPACE:
        errors.append(f"{rel}: namespace phải là {AVRO_NAMESPACE} (ADR-0004).")
    fields = {f.get("name"): f for f in schema.get("fields", [])}
    for required in ("eventId", "occurredAt"):
        if required not in fields:
            errors.append(f"{rel}: thiếu field bắt buộc `{required}` (eventId = outbox_event.id cho inbox).")
    for fname, f in fields.items():
        if fname and MONEY_NAME_RE.search(fname) and not _is_money_decimal(f.get("type")):
            errors.append(f"{rel}: field tiền `{fname}` phải là bytes decimal(19,2) (G3).")

    old_text = file_on_main(rel)
    if old_text:
        try:
            old_fields = {f.get("name"): f for f in json.loads(old_text).get("fields", [])}
        except json.JSONDecodeError:
            old_fields = {}
        for fname, f in fields.items():
            if fname not in old_fields and "default" not in f:
                errors.append(
                    f"{rel}: field mới `{fname}` phải có `default` để giữ BACKWARD (consumer mới đọc được "
                    'message cũ). VD: "type": ["null", ...], "default": null.'
                )
            elif fname in old_fields and json.dumps(old_fields[fname].get("type"), sort_keys=True) != json.dumps(
                f.get("type"), sort_keys=True
            ):
                errors.append(
                    f"{rel}: đổi kiểu field `{fname}` phá vỡ tương thích. Thêm field mới (có default) "
                    "hoặc tạo topic/schema .v2."
                )
    return errors


# ---------------------------------------------------------------- main
def main() -> None:
    data = read_input()
    tool_input = data.get("tool_input") or {}
    rel = rel_path(tool_input.get("file_path") or tool_input.get("notebook_path"))
    if not rel:
        return
    path = PROJECT_DIR / rel
    if not path.is_file():
        return

    target = target_of(rel)
    dirty = load_dirty()
    if target == "contracts" and rel.endswith(".avsc"):
        dirty.update(AVRO_CONSUMERS)
    elif target and target != "contracts":
        dirty.add(target)
    save_dirty(dirty)

    text = path.read_text(encoding="utf-8", errors="replace")
    errors: list[str] = []
    if rel.endswith(".java"):
        errors += check_java(rel, text)
    elif rel.endswith(".py") and target == PY_SERVICE:
        errors += check_python(rel, path)
    elif rel.endswith(".sql") and MIGRATION_DIR_RE.match(rel):
        errors += check_migration(rel, text)
    elif rel.endswith(".avsc"):
        errors += check_avro(rel, text)
    elif rel.endswith(".json"):
        try:
            json.loads(text)
        except json.JSONDecodeError as e:
            errors.append(f"{rel}: JSON không hợp lệ: {e}")
    elif rel.endswith((".yml", ".yaml")):
        try:
            import yaml  # type: ignore[import-untyped]  # có thì kiểm tra, không có thì bỏ qua
        except ImportError:
            yaml = None
        if yaml is not None:
            try:
                list(yaml.safe_load_all(text))
            except yaml.YAMLError as e:
                errors.append(f"{rel}: YAML không hợp lệ: {e}")

    if errors:
        block("[post-edit] Sửa các lỗi sau trước khi làm tiếp:\n- " + "\n- ".join(errors))


if __name__ == "__main__":
    main()
