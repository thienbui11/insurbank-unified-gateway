"""Đặc tả golden trong `mock-data/claims/invoices/` phải đúng là đầu ra của `evals.datagen.golden`.

Nếu ai đó sửa tay file JSON hoặc sửa script mà quên sinh lại, test này đỏ:
`uv run python -m evals.datagen.golden` để sinh lại.
"""

import pytest

from evals.datagen import golden
from evals.datagen.spec import DATA_CLASS, InvoiceSpec, dump_spec


@pytest.mark.parametrize("case_id", golden.CASE_ORDER)
def test_golden_file_matches_generator(case_id: str, golden_by_case: dict[str, InvoiceSpec]) -> None:
    on_disk = golden.spec_path(case_id).read_text(encoding="utf-8")
    assert on_disk == dump_spec(golden_by_case[case_id])


def test_golden_specs_cover_twelve_cases_in_order(golden_specs: list[InvoiceSpec]) -> None:
    assert [spec.labels.case_id for spec in golden_specs] == list(golden.CASE_ORDER)
    assert len({spec.doc_id for spec in golden_specs}) == 12
    assert all(spec.data_class == DATA_CLASS for spec in golden_specs)
