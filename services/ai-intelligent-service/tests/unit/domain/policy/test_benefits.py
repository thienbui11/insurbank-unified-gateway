"""Bảng quyền lợi có phiên bản (thiết kế tuần 8, mục 4).

Test quan trọng nhất là `test_every_number_appears_verbatim_in_its_source_clause`: bảng máy đọc được là
bản sao của văn bản quy tắc, nên sửa quy tắc mà quên sửa bảng thì test này đỏ.
"""

from decimal import Decimal
from pathlib import Path

import pytest
from insurbank_ai.domain.policy.benefits import (
    HealthSchedule,
    LineCategory,
    MotorSchedule,
    UnknownProductVersionError,
    schedule_for,
)

from insurbank_ai.domain.fraud import LineOfBusiness, SignalCode
from insurbank_ai.domain.policy.clause import Clause, parse_clauses

RULES_DIR = Path(__file__).resolve().parents[6] / "mock-data" / "policy-rules"


def _clauses(version: str) -> dict[str, Clause]:
    text = (RULES_DIR / f"{version}.md").read_text(encoding="utf-8")
    return {c.clause_id: c for c in parse_clauses(text)}


def test_health_schedule_matches_sk_2026_1() -> None:
    schedule = schedule_for("SK-2026.1")

    assert isinstance(schedule, HealthSchedule)
    assert schedule.line_of_business is LineOfBusiness.HEALTH
    assert schedule.inpatient_annual_limit == Decimal(100_000_000)
    assert schedule.bed_per_day == Decimal(2_000_000)
    assert schedule.bed_max_days == 60
    assert schedule.surgery_per_event == Decimal(50_000_000)
    assert schedule.outpatient_per_visit == Decimal(1_500_000)
    assert schedule.outpatient_copay == Decimal("0.20")
    assert schedule.line_exclusions == ("SK-5.1", "SK-5.2", "SK-5.3")


def test_motor_schedule_matches_xe_2026_1() -> None:
    schedule = schedule_for("XE-2026.1")

    assert isinstance(schedule, MotorSchedule)
    assert schedule.line_of_business is LineOfBusiness.MOTOR
    assert schedule.deductible == Decimal(500_000)
    assert schedule.alcohol_exclusion_clause == "XE-5.1"
    assert schedule.licence_exclusion_clause == "XE-5.2"
    assert schedule.line_exclusions == ("XE-5.4",)


def test_unknown_version_is_refused() -> None:
    with pytest.raises(UnknownProductVersionError, match=r"SK-1999\.1"):
        schedule_for("SK-1999.1")


@pytest.mark.parametrize("version", ["SK-2026.1", "XE-2026.1"])
def test_every_number_appears_verbatim_in_its_source_clause(version: str) -> None:
    clauses = _clauses(version)

    terms = schedule_for(version).text_terms()

    assert terms, "bảng phải khai báo các con số của nó"
    for clause_id, literal in terms:
        assert literal in clauses[clause_id].text, f"{literal!r} không có trong {clause_id}"


@pytest.mark.parametrize("version", ["SK-2026.1", "XE-2026.1"])
def test_every_referenced_clause_exists_in_the_same_version(version: str) -> None:
    clauses = _clauses(version)

    referenced = schedule_for(version).referenced_clauses()

    assert referenced <= clauses.keys()


def test_signal_clauses_follow_the_design_table() -> None:
    health = schedule_for("SK-2026.1")
    motor = schedule_for("XE-2026.1")

    assert health.signal_clauses[SignalCode.DUP_INVOICE] == "SK-6.2"
    assert health.signal_clauses[SignalCode.PRICE_INFLATION] == "SK-6.3"
    assert health.signal_clauses[SignalCode.EARLY_CLAIM] == "SK-3.1"
    assert motor.signal_clauses[SignalCode.DATE_INCONSISTENT] == "XE-5.3"
    assert motor.signal_clauses[SignalCode.PLATE_MISMATCH] == "XE-6.1"
    assert motor.signal_clauses[SignalCode.NON_PARTNER_NO_SURVEY] == "XE-4.1"
    assert SignalCode.PRICE_INFLATION not in motor.signal_clauses
    assert SignalCode.PROMPT_INJECTION not in health.signal_clauses


def test_health_line_category_comes_from_the_catalogue_code() -> None:
    schedule = schedule_for("SK-2026.1")
    assert isinstance(schedule, HealthSchedule)

    assert schedule.category_of("MED-ROOM-STD") is LineCategory.ROOM
    assert schedule.category_of("MED-APPX-LAP") is LineCategory.SURGERY
    assert schedule.category_of("MED-DISC-SURG") is LineCategory.SURGERY
    assert schedule.category_of("MED-CT-ABD") is LineCategory.OTHER
    assert schedule.category_of(None) is LineCategory.OTHER
