"""Rule và dashboard (`infra/observability`) chỉ được dùng số liệu và giá trị nhãn có thật ở `/metrics`.

Grafana không báo lỗi khi một số liệu bị đổi tên: ô chỉ trống, giống hệt lúc không có lời gọi nào. Payment và
Policy có `MonitoringContractIT` làm cùng việc này.
"""

import importlib.util
import json
from collections.abc import Iterator
from pathlib import Path
from types import ModuleType

import pytest
from fastapi.testclient import TestClient
from prometheus_client.parser import text_string_to_metric_families

from insurbank_ai.core.config import Settings
from insurbank_ai.main import create_app

# `check.py` đòi file này nhận đúng các tiền tố ghi cho AI Service trong `OWNERS`.
OWNED_PREFIXES = ("ai_",)
_CHECK = Path(__file__).parents[5] / "infra" / "observability" / "check.py"


def _load_check() -> ModuleType:
    """Dùng lại bộ đọc PromQL của `check.py`: chép lại một bản nữa thì hai bản sẽ hiểu khác nhau."""
    spec = importlib.util.spec_from_file_location("observability_check", _CHECK)
    assert spec is not None
    assert spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


check = _load_check()


def _expressions() -> Iterator[str]:
    for rules in (_CHECK.parent / "prometheus" / "rules").glob("*.yml"):
        yield from check.rule_expressions(rules.read_text(encoding="utf-8"))
    for dashboard in (_CHECK.parent / "grafana" / "dashboards").glob("*.json"):
        yield from check.dashboard_expressions(json.loads(dashboard.read_text(encoding="utf-8")))


@pytest.fixture(scope="module")
def samples() -> dict[str, list[dict[str, str]]]:
    """Tên mẫu số liệu ở `/metrics` → các bộ nhãn của nó."""
    text = TestClient(create_app(Settings(_env_file=None))).get("/metrics").text
    found: dict[str, list[dict[str, str]]] = {}
    for family in text_string_to_metric_families(text):
        for sample in family.samples:
            found.setdefault(sample.name, []).append(sample.labels)
    return found


def test_monitored_metrics_exist(samples: dict[str, list[dict[str, str]]]) -> None:
    names = {name for expr in _expressions() for name in check.metric_names(expr)}
    used = {name for name in names if name.startswith(OWNED_PREFIXES)}

    # Đọc được rỗng thì mọi khẳng định dưới đây đều đúng.
    assert "ai_llm_request_duration_seconds_count" in used
    assert used - samples.keys() == set()


def test_monitored_label_values_exist(samples: dict[str, list[dict[str, str]]]) -> None:
    filters = {
        matcher
        for expr in _expressions()
        for matcher in check.label_matchers(expr)
        if matcher[0].startswith(OWNED_PREFIXES)
    }

    assert ("ai_llm_request_duration_seconds_bucket", "outcome", "ok") in filters
    missing = {
        (name, label, value)
        for name, label, value in filters
        if not any(labels.get(label) == value for labels in samples.get(name, []))
    }
    assert missing == set()
