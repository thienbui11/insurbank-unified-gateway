"""Test luật tương thích hợp đồng sự kiện (ADR-0019). Chạy: `make contracts-test`."""

import copy
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import check

PATH = "contracts/events/E.avsc"
NAMESPACE = "com.insurbank.events.v1"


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
    return {"type": "record", "name": "E", "namespace": NAMESPACE, "fields": fields + list(extra), **over}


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

    def test_ignores_doc(self) -> None:
        new = with_field("amount", doc="Số tiền")
        new["doc"] = "Mô tả"
        self.assert_allowed(new)

    def test_blocks_reordered_fields(self) -> None:
        """Ghi bằng schema mới nhất trên Registry là ghi theo vị trí: đổi chỗ hai số tiền là gửi sai, không có lỗi."""
        claimed, approved = ({"name": n, "type": money(2)} for n in ("claimedAmount", "approvedAmount"))
        self.assert_blocked(event(claimed, approved), event(approved, claimed), "claimedAmount")

    def test_blocks_new_field_in_the_middle(self) -> None:
        new = event()
        new["fields"].insert(3, {"name": "x", "type": ["null", "string"], "default": None})
        self.assert_blocked(event(), new, "bankReference")

    def test_blocks_removing_optional_field_in_the_middle(self) -> None:
        last = {"name": "last", "type": "string"}
        new = event(last)
        new["fields"] = [f for f in new["fields"] if f["name"] != "note"]
        self.assert_blocked(event(last), new, "note")

    def test_blocks_replacing_an_optional_field_in_place(self) -> None:
        """Như đổi tên: giá trị của field cũ sẽ nằm trong field mới."""
        self.assert_blocked(event(), with_field("note", name="reason"), "note")


class HookTest(unittest.TestCase):
    """Hook `post_edit.py` mượn luật ở đây: đổi tên hàm hay sửa dở `check.py` không được làm hook tắt lặng lẽ."""

    HOOK = Path(__file__).resolve().parents[1] / ".claude/hooks/post_edit.py"

    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        (self.root / check.EVENTS_DIR).mkdir(parents=True)

    def edit(self, rel: str, text: str) -> tuple[int, str]:
        path = self.root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        env = {**os.environ, "CLAUDE_PROJECT_DIR": str(self.root), "PYTHONIOENCODING": "utf-8"}
        data = json.dumps({"tool_input": {"file_path": rel}}).encode()
        result = subprocess.run([sys.executable, self.HOOK], input=data, env=env, capture_output=True, check=False)
        return result.returncode, result.stderr.decode("utf-8")

    def edit_java(self) -> tuple[int, str]:
        path = "services/payment-service/src/main/java/com/insurbank/payment/domain/model/A.java"
        return self.edit(path, "class A { double amount; }")

    def test_applies_the_shared_rules(self) -> None:
        (self.root / "contracts/check.py").write_bytes(Path(check.__file__).read_bytes())
        code, message = self.edit(PATH, json.dumps(without("eventId")))
        self.assertEqual(2, code, message)
        self.assertIn("`eventId`", message)

    def test_other_checks_survive_a_broken_check_script(self) -> None:
        for script in (None, "def broken(:"):
            with self.subTest(script=script):
                if script:
                    (self.root / "contracts/check.py").write_text(script, encoding="utf-8")
                code, message = self.edit_java()
                self.assertEqual(2, code, message)
                self.assertIn("A.java", message)

    def test_reports_a_broken_check_script_on_contract_edits(self) -> None:
        code, message = self.edit(PATH, json.dumps(event()))
        self.assertEqual(2, code, message)
        self.assertIn("contracts/check.py", message)


class SchemaTest(unittest.TestCase):
    def assert_one_error(self, schema: dict, text: str) -> None:
        errors = check.schema_errors(PATH, schema)
        self.assertEqual(1, len(errors), errors)
        self.assertTrue(errors[0].startswith(PATH), errors)
        self.assertIn(text, errors[0])

    def test_accepts_a_valid_event(self) -> None:
        self.assertEqual([], check.schema_errors(PATH, event()))

    def test_rejects_other_namespace(self) -> None:
        self.assert_one_error(event(namespace="x"), "namespace")

    def test_rejects_non_record(self) -> None:
        self.assert_one_error(event(type="enum"), "record")

    def test_rejects_a_union_at_the_top_level(self) -> None:
        self.assertEqual(1, len(check.schema_errors(PATH, [event()])))

    def test_requires_event_id(self) -> None:
        self.assert_one_error(without("eventId"), "`eventId`")

    def test_requires_money_with_two_decimals(self) -> None:
        self.assert_one_error(with_field("amount", type=money(0)), "`amount`")


class RepositoryTest(unittest.TestCase):
    """Chạy trên một repo git tạm: `origin/main` có đúng một hợp đồng `E.avsc`."""

    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.git("init", "-q")
        self.write("E.avsc", event())
        self.publish()

    def git(self, *args: str) -> None:
        identity = ["-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false"]
        subprocess.run(["git", *identity, *args], cwd=self.root, check=True, capture_output=True)

    def publish(self) -> None:
        """Commit bản đang có và coi nó là `origin/main`."""
        self.git("add", "-A")
        self.git("commit", "-q", "-m", "x")
        self.git("update-ref", "refs/remotes/origin/main", "HEAD")

    def write(self, name: str, schema: dict) -> None:
        path = self.root / check.EVENTS_DIR / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(schema, ensure_ascii=False), encoding="utf-8")

    def assert_one_error(self, *texts: str) -> None:
        errors = check.check_repo(self.root)
        self.assertEqual(1, len(errors), errors)
        for text in texts:
            self.assertIn(text, errors[0])

    def test_unchanged_repo_is_clean(self) -> None:
        self.assertEqual([], check.check_repo(self.root))

    def test_reports_breaking_change_in_working_tree(self) -> None:
        """Chưa commit cũng phải thấy: chạy trên máy là để biết trước khi commit."""
        self.write("E.avsc", without("bankReference"))
        self.assert_one_error("E.avsc", "`bankReference`")

    def test_new_contract_is_allowed(self) -> None:
        self.write("F.avsc", event(name="F"))
        self.assertEqual([], check.check_repo(self.root))

    def test_new_contract_still_follows_the_rules(self) -> None:
        self.write("F.avsc", event(name="F", namespace="x"))
        self.assert_one_error("F.avsc", "namespace")

    def test_allows_a_breaking_change_as_a_v2_contract(self) -> None:
        """Thông báo lỗi khuyên tạo `.v2` thì làm theo phải được, kể cả khi cùng tên và nằm ở thư mục con."""
        v2 = {**without("bankReference"), "namespace": "com.insurbank.events.v2"}
        self.write("v2/E.avsc", v2)
        self.assertEqual([], check.check_repo(self.root))
        self.publish()
        self.assertEqual([], check.check_repo(self.root))

    def test_blocks_moving_a_contract_to_v2(self) -> None:
        self.write("E.avsc", event(namespace="com.insurbank.events.v2"))
        self.assert_one_error("E.avsc", "namespace")

    def test_blocks_deleted_contract(self) -> None:
        (self.root / PATH).unlink()
        self.write("F.avsc", event(name="F"))
        self.assert_one_error("E.avsc", "merge main")

    def test_allows_retired_contract(self) -> None:
        (self.root / PATH).unlink()
        with mock.patch.object(check, "RETIRED", frozenset({"E.avsc"})):
            self.assertEqual([], check.check_repo(self.root))

    def test_missing_main_is_an_error(self) -> None:
        with self.assertRaises(check.BaselineError):
            check.check_repo(self.root, "origin/khong-co")

    def test_main_without_contracts_is_an_error(self) -> None:
        (self.root / PATH).unlink()
        (self.root / "a.txt").write_text("a", encoding="utf-8")
        self.publish()
        self.write("E.avsc", event())
        with self.assertRaises(check.BaselineError):
            check.check_repo(self.root)

    def test_invalid_json_is_reported(self) -> None:
        (self.root / PATH).write_text("{", encoding="utf-8")
        self.assert_one_error("E.avsc", "JSON")

    def run_script(self) -> subprocess.CompletedProcess[bytes]:
        env = {**os.environ, "PYTHONIOENCODING": "cp1252", "PYTHONUTF8": "0"}
        return subprocess.run(
            [sys.executable, check.__file__], cwd=self.root, env=env, capture_output=True, check=False
        )

    def test_prints_vietnamese_on_a_windows_console(self) -> None:
        """Console Windows dùng cp1252: in thẳng thì văng UnicodeEncodeError, che mất lỗi thật."""
        self.write("E.avsc", without("bankReference"))
        result = self.run_script()
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertEqual(b"", result.stderr)
        self.assertIn("không xóa", result.stdout.decode("utf-8"))

    def test_script_fails_when_main_is_missing(self) -> None:
        self.git("update-ref", "-d", "refs/remotes/origin/main")
        result = self.run_script()
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn("origin/main", result.stdout.decode("utf-8"))


if __name__ == "__main__":
    unittest.main()
