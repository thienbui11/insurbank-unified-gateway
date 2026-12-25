"""Kiểm những thứ promtool không biết: dashboard trỏ đúng nguồn dữ liệu, mỗi cảnh báo có đúng một mục runbook, mỗi số
liệu đang dùng có một test nhận kiểm.

Chạy qua `make observability-test`. Chỉ dùng thư viện chuẩn để CI và máy local không phải cài gì.
"""

import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
RUNBOOK = "docs/runbook-alerts.md"
DATASOURCE_UID = "prometheus"  # provisioning/datasources/prometheus.yml

# Ai kiểm một số liệu có thật: tên, hoặc tiền tố nếu kết thúc bằng "_", tới các service có test (CONTRACT_TEST) phải nhận
# tiền tố đó. Danh sách rỗng là số liệu do Prometheus hay exporter sinh ra, không có code của mình để kiểm. Thiếu bảng này
# thì một tiền tố chưa ai nhận bị bỏ qua: đổi tên số liệu trong code, cảnh báo im lặng mà mọi test vẫn xanh.
OWNERS = {
    "payment_": ["payment"],
    "policy_": ["policy"],
    "outbox_": ["payment", "policy"],
    "resilience4j_": ["policy"],
    "process_": ["payment", "policy"],
    "ai_": ["ai"],
    "kafka_": [],
    "up": [],
    "ALERTS": [],
}
JAVA_TEST = "services/{0}-service/src/test/java/com/insurbank/{0}/infrastructure/observability/MonitoringContractIT.java"
CONTRACT_TEST = {
    "payment": JAVA_TEST.format("payment"),
    "policy": JAVA_TEST.format("policy"),
    "ai": "services/ai-intelligent-service/tests/unit/infrastructure/test_monitoring_contract.py",
}

LABEL_LISTS = r"\b(?:by|without|on|ignoring|group_left|group_right)\s*\([^)]*\)"
KEYWORDS = {"and", "or", "unless", "offset", "bool", "by", "without", "on", "ignoring", "group_left", "group_right"}


def metric_names(expr):
    """Tên số liệu trong một biểu thức PromQL. Đủ cho cú pháp đang dùng ở đây, không phải bộ đọc PromQL đầy đủ.

    >>> sorted(metric_names('sum by (job) (increase(a_total{result="failed"}[1h])) > 0 or b_seconds != b_seconds'))
    ['a_total', 'b_seconds']
    >>> sorted(metric_names('max by (t, p) (last_over_time(c{topic=~".+[.]DLT"}[1h] offset 1h)) unless on () d'))
    ['c', 'd']
    """
    # Thứ tự quan trọng: giá trị nhãn có thể chứa ngoặc, nên bỏ chuỗi trong nháy trước.
    for ignored in (r'"[^"]*"', r"\{[^}]*\}", r"\[[^\]]*\]", LABEL_LISTS):
        expr = re.sub(ignored, " ", expr)
    # Không đứng sau chữ số ("1h"), không phải tên hàm (theo sau là "(").
    names = re.findall(r"(?<![\w:])[a-zA-Z_:][\w:]*(?![\w:])(?!\s*\()", expr)
    return set(names) - KEYWORDS


def label_matchers(expr):
    """Giá trị nhãn mà biểu thức lọc theo: (số liệu, nhãn, giá trị). `!=`, `!~` không đòi giá trị nào phải có thật.

    >>> sorted(label_matchers('sum(a_total{x="1", y!="2"}) / b_count{x=~"3|4", y!~"5"}'))
    [('a_total', 'x', '1'), ('b_count', 'x', '3'), ('b_count', 'x', '4')]
    >>> label_matchers('sum by (x) (a_total)')
    set()
    """
    return {
        (name, label, value)
        for name, selector in re.findall(r"([a-zA-Z_:][\w:]*)\s*\{([^}]*)\}", expr)
        for label, operator, text in re.findall(r'(\w+)\s*(=~|!=|!~|=)\s*"([^"]*)"', selector)
        if operator in ("=", "=~")
        for value in (text.split("|") if operator == "=~" else [text])
    }


def rule_expressions(text):
    """`expr` của mỗi rule, dạng một dòng hoặc khối `|` (các dòng thụt sâu hơn chữ `expr`)."""
    return [
        first.lstrip("|") + block
        for _, first, block in re.findall(r"^( *)expr: *(.*)\n((?:\1 +.*\n)*)", text, flags=re.MULTILINE)
    ]


def dashboard_expressions(node):
    if isinstance(node, dict):
        if isinstance(node.get("expr"), str):
            yield node["expr"]
        for value in node.values():
            yield from dashboard_expressions(value)
    elif isinstance(node, list):
        for value in node:
            yield from dashboard_expressions(value)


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


def tested_expressions(text):
    """`expr` của mỗi `promql_expr_test` viết dạng khối; `expr: *tên` chỉ dùng lại một khối đã có."""
    return [
        block for _, block in re.findall(r"^( *)- expr: (?:&\w+ )?\|\n((?:\1 {3,}.*\n)+)", text, flags=re.MULTILINE)
    ]


def check_tested_expressions(errors):
    """Biểu thức được test phải là biểu thức dashboard đang dùng: sửa ô mà quên test thì test chứng minh cho ô cũ."""
    used = set()
    for file in sorted((HERE / "grafana/dashboards").glob("*.json")):
        try:
            board = json.loads(file.read_text(encoding="utf-8"))
        except ValueError:
            continue  # check_dashboards đã báo
        used.update(" ".join(expr.split()) for expr in dashboard_expressions(board))
    for file in sorted((HERE / "prometheus/tests").glob("*.yml")):
        text = file.read_text(encoding="utf-8")
        expressions = tested_expressions(text)
        written = len(re.findall(r"\bexpr: (?!\*)", text))
        if len(expressions) != written:
            errors.append(f"{file.name}: read {len(expressions)} of {written} tested expressions")
        for expr in expressions:
            expr = " ".join(expr.split())
            if expr not in used:
                errors.append(f"{file.name}: no dashboard panel uses the tested expression {expr!a}")


def owns(owner, name):
    return name.startswith(owner) if owner.endswith("_") else name == owner


def check_owners(errors):
    names = set()
    for file in sorted((HERE / "prometheus/rules").glob("*.yml")):
        text = file.read_text(encoding="utf-8")
        expressions = rule_expressions(text)
        alerts = len(re.findall(r"^\s*- alert:", text, flags=re.MULTILINE))
        if len(expressions) != alerts:
            errors.append(f"{file.name}: read {len(expressions)} expressions for {alerts} alerts")
        names.update(*map(metric_names, expressions))
    for file in sorted((HERE / "grafana/dashboards").glob("*.json")):
        try:
            board = json.loads(file.read_text(encoding="utf-8"))
        except ValueError:
            continue  # check_dashboards đã báo
        names.update(*map(metric_names, dashboard_expressions(board)))
    for name in sorted(names):
        owners = [owner for owner in OWNERS if owns(owner, name)]
        if not owners:
            errors.append(f"metric {name} has no owner in OWNERS")
        for owner in owners:
            for service in OWNERS[owner]:
                test = CONTRACT_TEST[service]
                if f'"{owner}"' not in (HERE.parent.parent / test).read_text(encoding="utf-8"):
                    error = f'{test} does not check "{owner}"'
                    if error not in errors:
                        errors.append(error)


def main():
    errors = []
    check_dashboards(errors)
    check_runbook(errors)
    check_owners(errors)
    check_tested_expressions(errors)
    for error in errors:
        print(f"ERROR {error}")
    print("dashboards, runbook and metric owners: " + ("FAILED" if errors else "OK"))
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
