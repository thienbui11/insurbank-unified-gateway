"""Test luật tương thích hợp đồng sự kiện (ADR-0019). Chạy: `make contracts-test`."""

import copy
import unittest

import check

PATH = "contracts/events/E.avsc"


def money(scale: int) -> dict:
    return {"type": "bytes", "logicalType": "decimal", "precision": 19, "scale": scale}


def event(*extra: dict, **over: object) -> dict:
    fields = [
        {"name": "eventId", "type": {"type": "string", "logicalType": "uuid"}},
        {"name": "occurredAt", "type": {"type": "long", "logicalType": "timestamp-millis"}},
        {"name": "amount", "type": money(2)},
        {"name": "bankReference", "type": "string"},
        {"name": "note", "type": ["null", "string"], "default": None},
    ]
    return {"type": "record", "name": "E", "namespace": check.NAMESPACE, "fields": fields + list(extra), **over}


def without(name: str) -> dict:
    schema = event()
    schema["fields"] = [f for f in schema["fields"] if f["name"] != name]
    return schema


def with_field(name: str, /, **changes: object) -> dict:
    schema = copy.deepcopy(event())
    next(f for f in schema["fields"] if f["name"] == name).update(changes)
    return schema


class CompatibilityTest(unittest.TestCase):
    def assert_blocked(self, old: dict, new: dict, name: str) -> None:
        errors = check.compatibility_errors(PATH, old, new)
        self.assertEqual(1, len(errors), errors)
        self.assertTrue(errors[0].startswith(PATH), errors)
        self.assertIn(f"`{name}`", errors[0])

    def assert_allowed(self, new: dict) -> None:
        self.assertEqual([], check.compatibility_errors(PATH, event(), new))

    def test_blocks_new_field_without_default(self) -> None:
        self.assert_blocked(event(), event({"name": "x", "type": "string"}), "x")

    def test_blocks_removed_required_field(self) -> None:
        self.assert_blocked(event(), without("bankReference"), "bankReference")

    def test_blocks_money_scale_change(self) -> None:
        """Avro coi là tương thích cả hai chiều, nhưng consumer cũ đọc 500.000 thành 5.000."""
        self.assert_blocked(event(), with_field("amount", type=money(0)), "amount")

    def test_blocks_widened_type(self) -> None:
        old, new = event({"name": "n", "type": "int"}), event({"name": "n", "type": "long"})
        self.assert_blocked(old, new, "n")

    def test_blocks_dropped_default(self) -> None:
        new = event()
        del new["fields"][-1]["default"]
        self.assert_blocked(event(), new, "note")

    def test_blocks_renamed_record(self) -> None:
        self.assert_blocked(event(), event(name="F"), "F")

    def test_rename_reports_both_sides(self) -> None:
        errors = check.compatibility_errors(PATH, event(), with_field("bankReference", name="bankRef"))
        self.assertEqual(2, len(errors), errors)
        self.assertTrue(any("`bankReference`" in e for e in errors), errors)
        self.assertTrue(any("`bankRef`" in e for e in errors), errors)

    def test_allows_same_schema(self) -> None:
        self.assert_allowed(event())

    def test_allows_new_field_with_default(self) -> None:
        self.assert_allowed(event({"name": "x", "type": ["null", "string"], "default": None}))

    def test_allows_removing_optional_field(self) -> None:
        self.assert_allowed(without("note"))

    def test_ignores_field_order_and_doc(self) -> None:
        new = with_field("amount", doc="Số tiền")
        new["doc"] = "Mô tả"
        new["fields"].reverse()
        self.assert_allowed(new)


class SchemaTest(unittest.TestCase):
    def assert_one_error(self, schema: dict, text: str) -> None:
        errors = check.schema_errors(PATH, schema)
        self.assertEqual(1, len(errors), errors)
        self.assertTrue(errors[0].startswith(PATH), errors)
        self.assertIn(text, errors[0])

    def test_accepts_a_valid_event(self) -> None:
        self.assertEqual([], check.schema_errors(PATH, event()))

    def test_rejects_other_namespace(self) -> None:
        self.assert_one_error(event(namespace="x"), check.NAMESPACE)

    def test_rejects_non_record(self) -> None:
        self.assert_one_error(event(type="enum"), "record")

    def test_requires_event_id(self) -> None:
        self.assert_one_error(without("eventId"), "`eventId`")

    def test_requires_money_with_two_decimals(self) -> None:
        self.assert_one_error(with_field("amount", type=money(0)), "`amount`")


if __name__ == "__main__":
    unittest.main()
