"""Test phần không cần cụm của scenarios.py: từ số liệu của hai DB và Kafka suy ra vi phạm nào."""

import dataclasses
import json
import unittest
from decimal import Decimal

import scenarios
from cluster import ClusterError
from scenarios import Account, Books, Installment

HEALTHY = Books(
    installments=[
        Installment("s-1", "PAID", "pay-1", succeeded=["pay-1"]),
        Installment("s-2", "PAID", "pay-2", succeeded=["pay-2"]),
    ],
    accounts=[
        Account("K8S-a-1", Decimal("4500000.00"), debits=1, entries=1),
        Account("K8S-a-2", Decimal("4500000.00"), debits=1, entries=1),
    ],
    unsent={"policy-db": {}, "payment-db": {}},
    dead_letters={"insurbank.policy.premium-due.v1.DLT": 0},
)


class ProblemsTest(unittest.TestCase):
    def problems(self, **changes: object) -> list[str]:
        return scenarios.problems(dataclasses.replace(HEALTHY, **changes), expected=2)

    def test_accepts_each_premium_collected_once(self) -> None:
        self.assertEqual(self.problems(), [])

    def test_names_the_account_debited_twice(self) -> None:
        twice = Account("K8S-a-2", Decimal("4500000.00"), debits=1, entries=2)

        self.assertEqual(
            self.problems(accounts=[HEALTHY.accounts[0], twice]),
            ["tài khoản K8S-a-2: 1 lệnh trừ thành công, 2 bút toán nợ, số dư 4500000.00; mong 1, 1, 4500000"],
        )

    def test_names_the_account_with_a_wrong_balance(self) -> None:
        wrong = Account("K8S-a-1", Decimal("4000000.00"), debits=1, entries=1)

        [problem] = self.problems(accounts=[wrong, HEALTHY.accounts[1]])

        self.assertIn("tài khoản K8S-a-1", problem)
        self.assertIn("số dư 4000000.00", problem)

    def test_counts_installments_that_are_not_paid(self) -> None:
        stuck = Installment("s-2", "COLLECTING", None, succeeded=[])

        self.assertIn(
            "mong 2 kỳ PAID, có COLLECTING: 1, PAID: 1", self.problems(installments=[HEALTHY.installments[0], stuck])
        )

    def test_reports_a_run_that_seeded_nothing(self) -> None:
        self.assertEqual(self.problems(installments=[], accounts=[]), ["mong 2 kỳ PAID, có không kỳ nào"])

    def test_names_the_installment_with_two_successful_payments(self) -> None:
        twice = Installment("s-2", "PAID", "pay-2", succeeded=["pay-2", "pay-3"])

        [problem] = self.problems(installments=[HEALTHY.installments[0], twice])

        self.assertIn("kỳ s-2: payment SUCCEEDED là pay-2, pay-3", problem)

    def test_policy_must_point_at_the_successful_payment(self) -> None:
        other = Installment("s-2", "PAID", "pay-9", succeeded=["pay-2"])

        [problem] = self.problems(installments=[HEALTHY.installments[0], other])

        self.assertIn("Policy ghi pay-9", problem)

    def test_reports_events_that_never_left_the_outbox(self) -> None:
        self.assertEqual(
            self.problems(unsent={"policy-db": {"FAILED": 1}, "payment-db": {}}), ["outbox của policy-db: FAILED: 1"]
        )

    def test_reports_dead_letters(self) -> None:
        self.assertEqual(
            self.problems(dead_letters={"insurbank.claim.approved.v1.DLT": 3}),
            ["insurbank.claim.approved.v1.DLT có 3 message"],
        )


class DeadLettersTest(unittest.TestCase):
    def test_adds_up_the_partitions_of_a_topic(self) -> None:
        self.assertEqual(
            scenarios.message_counts("a.DLT:0:2\na.DLT:1:0\na.DLT:2:1\nb.DLT:0:0\n"), {"a.DLT": 3, "b.DLT": 0}
        )


class ProofTest(unittest.TestCase):
    """Kịch bản mà không có lệnh trừ tiền nào vào lúc cần thử thì phải hỏng, dù sổ sách đúng."""

    def test_splits_debits_around_the_rollout(self) -> None:
        self.assertEqual(scenarios.split([1.0, 9.9, 10.0, 15.0, 20.0, 21.0], start=10.0, end=20.0), (2, 2, 2))

    def test_an_update_needs_debits_before_during_and_after(self) -> None:
        self.assertEqual(scenarios.quiet_phases((3, 8, 2)), [])
        self.assertEqual(scenarios.quiet_phases((3, 0, 2)), ["không có lệnh trừ tiền nào trong lúc thay pod"])
        self.assertEqual(len(scenarios.quiet_phases((0, 0, 0))), 3)

    def test_a_background_failure_fails_the_scenario(self) -> None:
        def broken() -> None:
            raise ClusterError("mất DB")

        with self.assertRaisesRegex(ClusterError, "mất DB"), scenarios.Repeat(broken):
            pass

    def test_any_background_error_fails_the_scenario(self) -> None:
        """Máy hết bộ nhớ thì subprocess ném OSError, không phải ClusterError. Số đo dừng ở đó mà kịch bản vẫn xanh."""

        def out_of_memory() -> None:
            raise OSError("paging file is too small")

        with self.assertRaisesRegex(OSError, "paging file"), scenarios.Repeat(out_of_memory):
            pass

    def test_an_update_starts_when_the_first_old_pod_stops(self) -> None:
        def killing(pod: str, at: str) -> dict:
            return {"involvedObject": {"name": pod}, "firstTimestamp": at}

        events = json.dumps(
            {
                "items": [
                    killing("payment-from-an-earlier-run", "2026-12-26T11:00:00Z"),
                    killing("payment-old-2", "2026-12-26T11:49:53Z"),
                    killing("payment-old-1", "2026-12-26T11:49:19Z"),
                ]
            }
        )

        self.assertEqual(scenarios.first_stop(events, {"payment-old-1", "payment-old-2"}), 1798285759.0)
        with self.assertRaisesRegex(ClusterError, "không thấy pod cũ nào tắt"):
            scenarios.first_stop(events, {"payment-never-stopped"})

    def test_measures_the_longest_pause_including_both_ends(self) -> None:
        self.assertEqual(scenarios.longest_pause([5.0, 12.0, 14.0, 40.0], start=10.0, end=20.0), 6.0)
        self.assertEqual(scenarios.longest_pause([11.0], start=10.0, end=50.0), 39.0)
        self.assertEqual(scenarios.longest_pause([], start=10.0, end=20.0), 10.0)

    def test_collection_that_stalls_fails_the_scenario(self) -> None:
        steady = [float(t) for t in range(0, 100, 5)]

        self.assertEqual(scenarios.stalls(steady, start=0.0, end=100.0), [])
        self.assertEqual(
            scenarios.stalls([1.0, 2.0, 95.0], start=0.0, end=100.0), ["thu phí đứng 93 giây, cho phép tối đa 30"]
        )

    def test_counts_the_premium_partitions_a_pod_reads(self) -> None:
        metrics = """# TYPE kafka_consumer_fetch_manager_records_lag gauge
kafka_consumer_fetch_manager_records_lag{client_id="c-1",partition="0",topic="insurbank_policy_premium-due_v1"} 0.0
kafka_consumer_fetch_manager_records_lag{client_id="c-2",partition="2",topic="insurbank_policy_premium-due_v1"} 0.0
kafka_consumer_fetch_manager_records_lag{client_id="c-4",partition="0",topic="insurbank_claim_approved_v1"} 0.0
kafka_consumer_fetch_manager_records_lag_avg{client_id="c-1",partition="0",topic="insurbank_policy_premium-due_v1"} 0.0
"""
        self.assertEqual(scenarios.premium_partitions(metrics), 2)

    def test_waiting_gives_up_and_says_for_what(self) -> None:
        with self.assertRaisesRegex(ClusterError, "lệnh trừ tiền đầu tiên"):
            scenarios.wait_for("lệnh trừ tiền đầu tiên", lambda: [], timeout_s=0, every_s=0)


if __name__ == "__main__":
    unittest.main()
