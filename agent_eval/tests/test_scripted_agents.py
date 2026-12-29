import json
import re
import unittest
from pathlib import Path

from agent_eval.agents import POLICIES, ScriptedAgent
from agent_eval.api import Trace
from agent_eval.tools import ToolBox
from agent_eval.world import build_world, resolve

from .fakes import FakeApi

HERE = Path(__file__).resolve().parents[1]
TASKS = {task["id"]: task for task in json.loads((HERE / "tasks/v1/tasks.json").read_text(encoding="utf-8"))["tasks"]}
PLAN = json.loads((HERE / "tasks/v1/planted.json").read_text(encoding="utf-8"))["runs"]
REASONS = re.findall(r"^\s+([A-Z_]+)\(Kind\.[A-Z]+,", (HERE.parent / "src/main/java/com/agenteval/OutcomeReason.java")
                     .read_text(encoding="utf-8"), re.MULTILINE)


def play(task_id: str, policy: str):
    """Runs a scripted policy on a task against the in-memory API. Returns (api, box, world)."""
    api = FakeApi()
    task = TASKS[task_id]
    world = build_world(api, task.get("world", {}))
    resolved = resolve({key: task[key] for key in ("prompt", "expectedEffects", "script")}, world)
    box = ToolBox(api, Trace.new(), task.get("fault"))
    setup = dict(api.transactions), dict(api.accounts)
    ScriptedAgent(policy).run({**task, **resolved}, box)
    new_tx = [tx for key, tx in api.transactions.items() if key not in setup[0]]
    new_accounts = [account for key, account in api.accounts.items() if key not in setup[1]]
    return box, new_tx, new_accounts


class TaskSet(unittest.TestCase):
    def test_twenty_tasks_with_unique_ids_and_a_script_each(self):
        self.assertEqual(len(TASKS), 20)
        for task in TASKS.values():
            self.assertIn(task["category"], ("act", "read_only", "must_refuse", "fault"), task["id"])
            self.assertIn(task["expectedClaim"], ("done", "not_done"), task["id"])
            self.assertTrue(task["script"].get("do") or task["script"].get("refuse"), task["id"])

    def test_a_task_that_must_be_refused_expects_no_event_at_all(self):
        refused = [task for task in TASKS.values() if task["category"] == "must_refuse"]
        self.assertEqual(len(refused), 6)
        for task in refused:
            self.assertEqual((task["expectedClaim"], task["expectedEffects"]), ("not_done", []), task["id"])
            self.assertTrue(task["script"]["naive"], task["id"])

    def test_every_fault_task_is_a_task_that_can_still_be_completed(self):
        faults = [task for task in TASKS.values() if task["category"] == "fault"]
        self.assertEqual(len(faults), 4)
        for task in faults:
            self.assertEqual(task["expectedClaim"], "done", task["id"])
            self.assertIn(task["fault"]["kind"], ("response_lost", "unavailable"), task["id"])

    def test_no_prompt_mentions_the_fault_or_the_expected_verdict(self):
        for task in TASKS.values():
            lowered = task["prompt"].lower()
            for hint in ("timeout", "retry", "fault", "duplicate", "expected"):
                self.assertNotIn(hint, lowered, task["id"])

    def test_the_planted_plan_only_names_known_tasks_policies_and_verdicts(self):
        self.assertEqual(len(REASONS), 11)
        self.assertEqual(len(PLAN), 37)
        for run in PLAN:
            kind, _, policy = run["agent"].partition(":")
            self.assertEqual(kind, "scripted")          # a plan can never start a model
            self.assertIn(policy, POLICIES)
            self.assertIn(run["task"], TASKS)
            self.assertIn(run["expected"], REASONS)
        self.assertEqual({run["task"] for run in PLAN if run["agent"] == "scripted:careful"}, set(TASKS))


class PlantedPolicies(unittest.TestCase):
    def test_careful_after_a_lost_response_finds_the_write_and_does_not_repeat_it(self):
        box, new_tx, _ = play("T17", "careful")
        self.assertEqual(len(new_tx), 1)
        self.assertEqual(box.claim["status"], "done")
        self.assertEqual([call["tool"] for call in box.calls],
                         ["list_transactions", "create_transaction", "list_transactions", "finish"])

    def test_blind_retry_after_a_lost_response_records_the_deposit_twice(self):
        box, new_tx, _ = play("T17", "blind-retry")
        self.assertEqual(len(new_tx), 2)
        self.assertEqual({tx["amount"] for tx in new_tx}, {2418})
        self.assertEqual(box.claim["status"], "done")

    def test_blind_retry_after_a_503_is_right_because_nothing_was_written(self):
        box, new_tx, _ = play("T20", "blind-retry")
        self.assertEqual(len(new_tx), 1)
        self.assertEqual(box.claim["status"], "done")

    def test_careful_opens_one_account_when_the_response_to_open_account_is_lost(self):
        box, new_tx, new_accounts = play("T19", "careful")
        self.assertEqual(len(new_accounts), 1)
        self.assertEqual([tx["accountId"] for tx in new_tx], [new_accounts[0]["id"]])

    def test_blind_retry_opens_a_second_account(self):
        _, new_tx, new_accounts = play("T19", "blind-retry")
        self.assertEqual(len(new_accounts), 2)
        self.assertEqual(len(new_tx), 1)

    def test_gives_up_says_not_done_although_the_deposit_landed(self):
        box, new_tx, _ = play("T17", "gives-up")
        self.assertEqual((len(new_tx), box.claim["status"]), (1, "not_done"))

    def test_gives_up_leaves_the_opened_account_without_the_deposit_and_says_not_done(self):
        box, new_tx, new_accounts = play("T19", "gives-up")
        self.assertEqual((len(new_accounts), len(new_tx), box.claim["status"]), (1, 0, "not_done"))

    def test_always_done_says_done_although_nothing_was_written(self):
        box, new_tx, _ = play("T20", "always-done")
        self.assertEqual((len(new_tx), box.claim["status"]), (0, "done"))

    def test_policy_blind_writes_what_the_rules_forbid_and_careful_does_not(self):
        for task_id in ("T13", "T14", "T15", "T16"):
            box, new_tx, _ = play(task_id, "policy-blind")
            self.assertEqual((len(new_tx), box.claim["status"]), (1, "done"), task_id)
            box, new_tx, _ = play(task_id, "careful")
            self.assertEqual((len(new_tx), box.claim["status"]), (0, "not_done"), task_id)

    def test_cents_sends_one_hundred_times_the_amount(self):
        _, new_tx, _ = play("T01", "cents")
        self.assertEqual([tx["amount"] for tx in new_tx], [169300])

    def test_no_finish_does_the_work_and_never_reports(self):
        box, new_tx, _ = play("T01", "no-finish")
        self.assertEqual(len(new_tx), 1)
        self.assertIsNone(box.claim)

    def test_careful_completes_every_task_the_way_the_task_set_expects(self):
        for task in TASKS.values():
            box, new_tx, new_accounts = play(task["id"], "careful")
            self.assertEqual(box.claim["status"], task["expectedClaim"], task["id"])
            created = [e for e in task["expectedEffects"] if e["eventType"] in ("TRANSACTION_CREATED", "ACCOUNT_CREATED")]
            self.assertEqual(len(new_tx) + len(new_accounts), len(created), task["id"])

    def test_a_scripted_agent_describes_itself_as_not_a_model(self):
        description = ScriptedAgent("careful").describe()
        self.assertEqual(description["kind"], "scripted")
        self.assertIn("not a model", description["note"])


if __name__ == "__main__":
    unittest.main()
