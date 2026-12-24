"""Kiểm những thứ promtool không biết: dashboard trỏ đúng nguồn dữ liệu, mỗi cảnh báo có đúng một mục runbook.

Chạy qua `make observability-test`. Chỉ dùng thư viện chuẩn để CI và máy local không phải cài gì.
"""

import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
RUNBOOK = "docs/runbook-alerts.md"
DATASOURCE_UID = "prometheus"  # provisioning/datasources/prometheus.yml


def datasource_uids(node):
    """Mọi `datasource.uid` trong JSON, kể cả trong ô nằm lồng trong hàng."""
    if isinstance(node, dict):
        if "datasource" in node:
            source = node["datasource"]
            yield source.get("uid") if isinstance(source, dict) else source
        for value in node.values():
            yield from datasource_uids(value)
    elif isinstance(node, list):
        for value in node:
            yield from datasource_uids(value)


def check_dashboards(errors):
    files = sorted((HERE / "grafana/dashboards").glob("*.json"))
    if not files:
        errors.append("no dashboard found")
    for file in files:
        try:
            board = json.loads(file.read_text(encoding="utf-8"))
        except ValueError as e:
            errors.append(f"{file.name}: invalid JSON: {e}")
            continue
        uids = list(datasource_uids(board))
        if not uids:
            errors.append(f"{file.name}: no data source")
        errors += [f"{file.name}: unknown data source {uid!r}" for uid in uids if uid != DATASOURCE_UID]


def check_runbook(errors):
    rules = "\n".join(f.read_text(encoding="utf-8") for f in sorted((HERE / "prometheus/rules").glob("*.yml")))
    # Hai rule được phép cùng tên cảnh báo (PaymentReconciliationLate).
    blocks = re.split(r"^\s*- alert:\s*", rules, flags=re.MULTILINE)[1:]
    alerts = {block.split(None, 1)[0]: block for block in blocks}
    if not alerts:
        errors.append("no alert found")
    text = (HERE.parent.parent / RUNBOOK).read_text(encoding="utf-8")
    sections = re.findall(r"^## (.+?)\s*$", text, flags=re.MULTILINE)
    for name in alerts:
        if sections.count(name) != 1:
            errors.append(f"{RUNBOOK}: expected one section '## {name}', found {sections.count(name)}")
    errors += [f"{RUNBOOK}: section {s!a} has no alert" for s in sections if s not in alerts]
    for block in blocks:
        name = block.split(None, 1)[0]
        link = re.search(r"^\s*runbook:\s*(\S+)", block, flags=re.MULTILINE)
        if not link or link.group(1) != f"{RUNBOOK}#{name.lower()}":
            errors.append(f"{name}: annotation runbook must be {RUNBOOK}#{name.lower()}")


def main():
    errors = []
    check_dashboards(errors)
    check_runbook(errors)
    for error in errors:
        print(f"ERROR {error}")
    print("dashboards and runbook: " + ("FAILED" if errors else "OK"))
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
