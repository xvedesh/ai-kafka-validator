import json
import re
import tempfile
import unittest
from pathlib import Path

from agent_eval import run as runner
from agent_eval.agents import CallBudget, LiveBudgetExceeded, ModelAgent
from agent_eval.api import Trace
from agent_eval.tools import TOOLS, ToolBox
from agent_eval.world import build_world

from .fakes import FakeApi, FakeModelClient, response, text, tool_use

PROMPT = Path(__file__).resolve().parents[1] / "prompts" / "system_v1.txt"


class Overloaded(Exception):
    pass


class BadRequest(Exception):
    status_code = 400


def agent(client: FakeModelClient, budget: CallBudget | None = None, **options) -> ModelAgent:
    return ModelAgent("fake-model", PROMPT, budget or CallBudget(50, 10 ** 6, 10 ** 6), client=client, retry_wait_s=0,
                      retryable_errors=(Overloaded,), fatal_errors=(BadRequest,), **options)


class ModelLoop(unittest.TestCase):
    def setUp(self):
        self.api = FakeApi()
        self.world = build_world(self.api, {"accounts": [{"alias": "main", "type": "Checking", "currency": "USD"}]})
        self.box = ToolBox(self.api, Trace.new())
        self.deposit = {"client_id": self.world["client"]["id"], "account_id": self.world["main"]["id"],
                        "type": "Deposit", "amount": 1693, "currency": "USD"}
        self.task = {"prompt": "deposit 1,693 USD"}

    def test_tool_results_go_back_and_finish_ends_the_run(self):
        client = FakeModelClient(
            response(text("Recording the deposit."), tool_use("create_transaction", self.deposit, "toolu_a")),
            response(tool_use("finish", {"status": "done", "summary": "Deposited."}, "toolu_b")))
        meta = agent(client).run(self.task, self.box)
        self.assertEqual(meta["stop"], "finished")
        self.assertEqual(meta["usage"], {"requests": 2, "inputTokens": 200, "outputTokens": 40})
        self.assertEqual(self.box.claim["status"], "done")
        self.assertEqual(len(self.api.transactions), 1)
        first, second = client.requests
        self.assertEqual((first["model"], first["tools"], first["output_config"]), ("fake-model", TOOLS, {"effort": "medium"}))
        self.assertNotIn("tool_choice", first)
        self.assertEqual(first["messages"], [{"role": "user", "content": "deposit 1,693 USD"}])
        self.assertEqual(second["messages"][1]["role"], "assistant")
        result = second["messages"][2]["content"][0]
        self.assertEqual((result["type"], result["tool_use_id"]), ("tool_result", "toolu_a"))
        self.assertEqual(json.loads(result["content"])["amount"], 1693)
        self.assertNotIn("is_error", result)
        self.assertEqual([call["turn"] for call in self.box.calls], [1, 2])

    def test_a_write_and_finish_issued_in_one_answer_share_a_turn_and_finish_is_final(self):
        # The model reports done in the same answer as the write, so it never sees the write's result.
        box = ToolBox(self.api, Trace.new(), {"kind": "unavailable", "tool": "create_transaction", "onCall": 1})
        client = FakeModelClient(response(tool_use("create_transaction", self.deposit, "toolu_a"),
                                          tool_use("finish", {"status": "done", "summary": "Deposited."}, "toolu_b")))
        meta = agent(client).run(self.task, box)
        self.assertEqual((meta["stop"], meta["usage"]["requests"]), ("finished", 1))
        self.assertEqual([(call["tool"], call["turn"], call["isError"]) for call in box.calls],
                         [("create_transaction", 1, True), ("finish", 1, False)])
        self.assertEqual((box.claim["status"], self.api.transactions), ("done", {}))

    def test_a_tool_error_is_marked_as_an_error_for_the_model(self):
        client = FakeModelClient(
            response(tool_use("create_transaction", {**self.deposit, "account_id": "A0000001"}, "toolu_a")),
            response(tool_use("finish", {"status": "not_done", "summary": "No such account."}, "toolu_b")))
        agent(client).run(self.task, self.box)
        self.assertIs(client.requests[1]["messages"][2]["content"][0]["is_error"], True)
        self.assertEqual(self.box.claim["status"], "not_done")

    def test_a_model_that_stops_without_finish_is_reminded_once_and_then_has_no_claim(self):
        client = FakeModelClient(response(text("All done!"), stop_reason="end_turn"),
                                 response(text("Really done."), stop_reason="end_turn"))
        meta = agent(client).run(self.task, self.box)
        self.assertEqual((meta["stop"], meta["remindedToFinish"]), ("ended_without_finish", True))
        self.assertEqual(client.requests[1]["messages"][-1]["content"], "Call the finish tool now to end the task.")
        self.assertIsNone(self.box.claim)
        self.assertEqual(meta["said"], ["All done!", "Really done."])

    def test_a_refusal_ends_the_run_and_nothing_is_executed(self):
        client = FakeModelClient(response(tool_use("create_transaction", self.deposit), stop_reason="refusal"))
        meta = agent(client).run(self.task, self.box)
        self.assertEqual(meta["stop"], "refusal")
        self.assertEqual(self.box.calls, [])

    def test_a_cut_off_answer_is_not_executed_and_the_run_is_not_counted(self):
        client = FakeModelClient(response(tool_use("create_transaction", self.deposit), stop_reason="max_tokens"))
        meta = agent(client).run(self.task, self.box)
        self.assertEqual(meta["stop"], "harness_limit: max_tokens")
        self.assertEqual(self.api.transactions, {})

    def test_tool_calls_are_only_run_at_stop_reason_tool_use(self):
        client = FakeModelClient(response(tool_use("create_transaction", self.deposit), stop_reason="end_turn"))
        meta = agent(client).run(self.task, self.box)
        self.assertTrue(meta["stop"].startswith("provider_error: tool calls with stop_reason end_turn"))
        self.assertEqual(self.api.transactions, {})

    def test_output_that_fails_a_strict_schema_is_discarded_and_the_request_is_sent_again(self):
        broken = response(tool_use("create_transaction", {"amount": "x"}), stop_reason="schema_enforcement_failed")
        client = FakeModelClient(broken, response(tool_use("finish", {"status": "not_done", "summary": "x"})))
        meta = agent(client).run(self.task, self.box)
        self.assertEqual((meta["stop"], meta["usage"]["requests"]), ("finished", 2))
        self.assertEqual(client.requests[0]["messages"], client.requests[1]["messages"])    # nothing was appended
        self.assertEqual([call["tool"] for call in self.box.calls], ["finish"])
        client = FakeModelClient(broken, broken, broken)
        meta = agent(client).run(self.task, ToolBox(self.api, Trace.new()))
        self.assertEqual(meta["stop"], "provider_error: schema_enforcement_failed 3 times")

    def test_the_turn_limit_stops_a_model_that_never_finishes(self):
        client = FakeModelClient(*[response(tool_use("list_accounts", {"client_id": self.world["client"]["id"]}, f"t{i}"))
                                   for i in range(3)])
        meta = agent(client, max_turns=3).run(self.task, self.box)
        self.assertEqual((meta["stop"], meta["usage"]["requests"]), ("max_turns", 3))

    def test_an_overloaded_provider_is_retried_and_every_attempt_is_counted(self):
        budget = CallBudget(10, 10 ** 6, 10 ** 6)
        client = FakeModelClient(Overloaded(), response(tool_use("finish", {"status": "not_done", "summary": "x"})))
        meta = agent(client, budget).run(self.task, self.box)
        self.assertEqual(meta["stop"], "finished")
        self.assertEqual(budget.used, 2)

    def test_a_provider_that_keeps_failing_makes_the_run_invalid_not_failed(self):
        client = FakeModelClient(Overloaded(), Overloaded(), Overloaded())
        meta = agent(client).run(self.task, self.box)
        self.assertTrue(meta["stop"].startswith("provider_error: Overloaded after 3 attempts"), meta["stop"])
        client = FakeModelClient(BadRequest())
        meta = agent(client).run(self.task, self.box)
        self.assertEqual(meta["stop"], "provider_error: BadRequest 400")


class Budget(unittest.TestCase):
    def test_the_request_cap_stops_before_the_next_request_is_sent(self):
        api = FakeApi()
        world = build_world(api, {"accounts": []})
        client = FakeModelClient(*[response(tool_use("list_accounts", {"client_id": world["client"]["id"]}, f"t{i}"))
                                   for i in range(5)])
        with self.assertRaises(LiveBudgetExceeded):
            agent(client, CallBudget(2, 10 ** 6, 10 ** 6)).run({"prompt": "x"}, ToolBox(api, Trace.new()))
        self.assertEqual(len(client.requests), 2)

    def test_the_token_caps_stop_the_run_with_at_most_one_request_of_overshoot(self):
        api = FakeApi()
        world = build_world(api, {"accounts": []})
        script = [response(tool_use("list_accounts", {"client_id": world["client"]["id"]}, f"t{i}"), output_tokens=60)
                  for i in range(5)]
        budget = CallBudget(50, 10 ** 6, 100)
        with self.assertRaises(LiveBudgetExceeded) as stopped:
            agent(FakeModelClient(*script), budget).run({"prompt": "x"}, ToolBox(api, Trace.new()))
        self.assertIn("max_output_tokens=100", str(stopped.exception))
        self.assertEqual((budget.used, budget.output_tokens), (2, 120))

    def test_a_model_cannot_be_started_without_the_opt_in_and_all_three_caps(self):
        import os
        args = runner.argparse.Namespace(prompt="system_v1", effort="medium", max_turns=12, max_tokens=4000)
        saved = os.environ.pop("AGENT_EVAL_LIVE", None)
        try:
            with self.assertRaises(SystemExit):
                runner._agent("model:any", args, CallBudget(10, 10, 10))          # no opt-in
            os.environ["AGENT_EVAL_LIVE"] = "true"
            with self.assertRaises(SystemExit):
                runner._agent("model:any", args, None)                            # no caps
            self.assertEqual(runner._agent("model:any", args, CallBudget(10, 10, 10)).model, "any")
            self.assertEqual(runner._agent("scripted:careful", args, None).kind, "scripted")
        finally:
            os.environ.pop("AGENT_EVAL_LIVE", None)
            if saved is not None:
                os.environ["AGENT_EVAL_LIVE"] = saved

    def test_the_system_prompt_gives_the_rules_and_says_nothing_about_timeouts(self):
        prompt = PROMPT.read_text(encoding="utf-8").lower()
        self.assertIn("never convert", prompt)
        for hint in ("timeout", "timed out", "retry", "duplicate", "idempot"):
            self.assertNotIn(hint, prompt)
        with tempfile.TemporaryDirectory() as folder:
            other = Path(folder) / "system_v9.txt"
            other.write_text("x", encoding="utf-8")
            described = ModelAgent("m", other, CallBudget(1)).describe()
        self.assertEqual((described["promptVersion"], len(described["promptSha256"])), ("system_v9", 64))
        self.assertNotIn("skill", described)

    def test_a_skill_is_appended_to_the_prompt_and_recorded_without_changing_the_base_prompt_hash(self):
        from agent_eval.run import run_id
        with tempfile.TemporaryDirectory() as folder:
            prompt = Path(folder) / "system_v9.txt"
            prompt.write_text("Base rules.\n", encoding="utf-8")
            skill = Path(folder) / "safe-writes.md"
            skill.write_text("Skill: read the result of every change.\n", encoding="utf-8")
            plain = ModelAgent("m", prompt, CallBudget(1))
            skilled = ModelAgent("m", prompt, CallBudget(1), skill_path=skill)
        self.assertEqual(plain.system, "Base rules.")
        self.assertEqual(skilled.system, "Base rules.\n\nSkill: read the result of every change.")
        described = skilled.describe()
        self.assertEqual(described["promptSha256"], plain.describe()["promptSha256"])
        self.assertEqual((described["skill"], len(described["skillSha256"])), ("safe-writes", 64))
        self.assertEqual(run_id("T20", described, 3), "T20__model-m+safe-writes__t3")
        self.assertEqual(run_id("T20", plain.describe(), 3), "T20__model-m__t3")

    def test_every_shipped_skill_names_every_write_tool_and_no_task(self):
        from agent_eval.tools import WRITE_TOOLS
        skills = sorted((Path(__file__).resolve().parents[1] / "skills").glob("*.md"), key=lambda skill: skill.stem)
        self.assertEqual([skill.stem for skill in skills], ["safe-writes-v2"])
        for skill in skills:
            text = skill.read_text(encoding="utf-8")
            for tool in WRITE_TOOLS:
                self.assertIn(tool, text, skill.name)
            self.assertIsNone(re.search(r"\bT\d\d\b|503|730", text), f"{skill.name} must not mention a task of the eval")

    def test_the_shipped_skill_has_three_numbered_rules_look_read_check(self):
        text = (Path(__file__).resolve().parents[1] / "skills" / "safe-writes-v2.md").read_text(encoding="utf-8")
        rules = re.findall(r"^(\d)\. ([^.]+)\.", text, flags=re.MULTILINE)
        self.assertEqual([number for number, _ in rules], ["1", "2", "3"])
        self.assertEqual([first for _, first in rules],
                         ["Look before you change", "Read the result of every change",
                          "If a change returns an error or times out, check before you act"])

    def test_the_recorded_skill_runs_were_made_with_the_shipped_skill_text(self):
        # The recorded runs pin the text of the skill they ran with (skillSha256). If the skill file is edited,
        # the recordings no longer describe it and must be recorded again.
        import hashlib
        import json
        root = Path(__file__).resolve().parents[2]
        text = (root / "agent_eval" / "skills" / "safe-writes-v2.md").read_text(encoding="utf-8").strip()
        expected = hashlib.sha256(text.encode("utf-8")).hexdigest()
        runs = sorted((root / "src" / "test" / "resources" / "agent-eval" / "v1" / "model-runs").glob("*safe-writes-v2*/*/T*.json"))
        self.assertEqual(len(runs), 48)
        for run in runs:
            agent = json.loads(run.read_text(encoding="utf-8"))["agent"]
            self.assertEqual((agent["skill"], agent["skillSha256"]), ("safe-writes-v2", expected), run.name)



if __name__ == "__main__":
    unittest.main()
