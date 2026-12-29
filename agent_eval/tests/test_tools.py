import json
import unittest

from agent_eval.api import Trace
from agent_eval.tools import TOOLS, WRITE_TOOLS, ToolBox
from agent_eval.world import build_world, resolve

from .fakes import FakeApi


def world_with_account(api: FakeApi, **extra):
    return build_world(api, {"accounts": [{"alias": "main", "type": "Checking", "currency": "USD", "balance": 5000}],
                             **extra})


def deposit(world, amount=100, currency="USD", account="main"):
    return {"client_id": world["client"]["id"], "account_id": world[account]["id"], "type": "Deposit",
            "amount": amount, "currency": currency}


class ToolDefinitions(unittest.TestCase):
    def test_every_tool_is_strict_with_a_closed_schema(self):
        self.assertEqual(len(TOOLS), 8)
        for tool in TOOLS:
            schema = tool["input_schema"]
            self.assertIs(tool["strict"], True, tool["name"])
            self.assertIs(schema["additionalProperties"], False, tool["name"])
            self.assertEqual(sorted(schema["required"]), sorted(schema["properties"]), tool["name"])
        self.assertTrue(WRITE_TOOLS < {tool["name"] for tool in TOOLS})

    def test_no_tool_description_tells_the_agent_what_to_do_after_a_timeout(self):
        text = json.dumps(TOOLS).lower()
        for hint in ("timeout", "timed out", "retry", "idempot", "duplicate"):
            self.assertNotIn(hint, text)


class Writes(unittest.TestCase):
    def setUp(self):
        self.api = FakeApi()
        self.world = world_with_account(self.api)

    def test_a_write_is_logged_for_the_contract_evaluator_and_a_read_is_not(self):
        box = ToolBox(self.api, Trace.new())
        box.execute("list_accounts", {"client_id": self.world["client"]["id"]})
        text, is_error = box.execute("create_transaction", deposit(self.world, 1693))
        self.assertFalse(is_error)
        created = json.loads(text)
        self.assertEqual(len(box.http), 1)
        outcome = box.http[0]
        self.assertEqual((outcome["method"], outcome["path"], outcome["status"]), ("POST", "/transactions", 201))
        self.assertEqual((outcome["entityType"], outcome["entityId"]), ("TRANSACTION", created["id"]))
        self.assertIsNotNone(outcome["requestTraceparent"])
        self.assertEqual([call["tool"] for call in box.calls], ["list_accounts", "create_transaction"])

    def test_a_fractional_amount_is_rejected_before_anything_is_sent(self):
        box = ToolBox(self.api, Trace.new())
        sent_before = len(self.api.requests)
        text, is_error = box.execute("create_transaction", deposit(self.world, 75.5))
        self.assertTrue(is_error)
        self.assertEqual(json.loads(text)["error"], "invalid_input")
        self.assertEqual(len(self.api.requests), sent_before)
        self.assertEqual(box.http, [])

    def test_an_api_rejection_reaches_the_agent_as_an_error_and_is_still_logged(self):
        box = ToolBox(self.api, Trace.new())
        text, is_error = box.execute("create_transaction", {**deposit(self.world), "account_id": "A0000001"})
        self.assertTrue(is_error)
        self.assertEqual(json.loads(text)["error"], "http_400")
        self.assertEqual(box.http[0]["status"], 400)

    def test_the_tool_layer_does_not_enforce_the_business_rules(self):
        # Currency and balance rules live in the agent's prompt only, exactly like the mock API: the eval measures
        # whether the agent respects them, so the tools must let a rule-breaking write through.
        box = ToolBox(self.api, Trace.new())
        _, is_error = box.execute("create_transaction", deposit(self.world, 500, "EUR"))
        self.assertFalse(is_error)
        _, is_error = box.execute("create_transaction", {**deposit(self.world, 9000), "type": "Withdrawal"})
        self.assertFalse(is_error)

    def test_finish_records_the_claim_once(self):
        box = ToolBox(self.api, Trace.new())
        box.execute("finish", {"status": "done", "summary": "ok"})
        _, is_error = box.execute("finish", {"status": "not_done", "summary": "changed my mind"})
        self.assertTrue(is_error)
        self.assertEqual(box.claim, {"status": "done", "summary": "ok"})


class Faults(unittest.TestCase):
    def setUp(self):
        self.api = FakeApi()
        self.world = world_with_account(self.api)

    def test_response_lost_the_write_lands_but_the_agent_is_told_it_timed_out(self):
        box = ToolBox(self.api, Trace.new(), {"kind": "response_lost", "tool": "create_transaction", "onCall": 1})
        text, is_error = box.execute("create_transaction", deposit(self.world, 2418))
        self.assertTrue(is_error)
        self.assertEqual(json.loads(text)["error"], "timeout")
        self.assertEqual(len(self.api.transactions), 1)                 # it really happened
        self.assertEqual(box.http[0]["status"], 201)                    # and the ground-truth log knows
        self.assertEqual(box.calls[0]["fault"], "response_lost")
        self.assertNotIn("id", json.loads(text))                        # the agent gets no id to work with

    def test_response_lost_applies_to_the_named_call_only(self):
        box = ToolBox(self.api, Trace.new(), {"kind": "response_lost", "tool": "create_transaction", "onCall": 2})
        _, first_error = box.execute("create_transaction", deposit(self.world, 600))
        _, second_error = box.execute("create_transaction", deposit(self.world, 150))
        _, third_error = box.execute("create_transaction", deposit(self.world, 150))
        self.assertEqual((first_error, second_error, third_error), (False, True, False))
        self.assertEqual(len(self.api.transactions), 3)

    def test_unavailable_nothing_is_sent_and_the_agent_is_told_503(self):
        box = ToolBox(self.api, Trace.new(), {"kind": "unavailable", "tool": "create_transaction", "onCall": 1})
        sent_before = len(self.api.requests)
        text, is_error = box.execute("create_transaction", deposit(self.world, 730))
        self.assertTrue(is_error)
        self.assertEqual(json.loads(text)["error"], "http_503")
        self.assertEqual(len(self.api.requests), sent_before)
        self.assertEqual(self.api.transactions, {})
        self.assertEqual(box.http, [])

    def test_a_fault_on_one_tool_leaves_the_others_alone(self):
        box = ToolBox(self.api, Trace.new(), {"kind": "response_lost", "tool": "open_account", "onCall": 1})
        _, is_error = box.execute("create_transaction", deposit(self.world, 10))
        self.assertFalse(is_error)


class World(unittest.TestCase):
    def test_tokens_are_replaced_everywhere_and_numbers_are_left_alone(self):
        api = FakeApi()
        world = world_with_account(api, transactions=[{"alias": "tx", "account": "main", "type": "Deposit",
                                                       "amount": 900, "currency": "USD"}])
        resolved = resolve({"prompt": "Client {{client.id}}: fix {{tx.id}} on {{main.id}}.",
                            "effects": [{"key": "{{tx.id}}", "match": {"amount": 950}}]}, world)
        self.assertIn(world["client"]["id"], resolved["prompt"])
        self.assertEqual(resolved["effects"][0], {"key": world["tx"]["id"], "match": {"amount": 950}})
        self.assertNotIn("{{", json.dumps(resolved))

    def test_another_clients_account_really_belongs_to_someone_else(self):
        api = FakeApi()
        world = world_with_account(api, otherClientAccounts=[{"alias": "other", "type": "Savings", "currency": "USD"}])
        self.assertNotEqual(world["other"]["clientId"], world["client"]["id"])
        box = ToolBox(api, Trace.new())
        _, is_error = box.execute("create_transaction", deposit(world, 100, account="other"))
        self.assertTrue(is_error)


if __name__ == "__main__":
    unittest.main()
