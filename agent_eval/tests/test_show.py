"""show prints what a run file holds: calls with their step, the claim and the Kafka events. Offline."""
import unittest

from agent_eval.show import describe

CLIENT = "53ac3970-3b2f-4459-9df6-96be9ff010db"


def run_file(calls, events, turn=True):
    tool_calls = []
    for n, (step, tool, given, result, is_error) in enumerate(calls, start=1):
        tool_calls.append({"n": n, "turn": step if turn else None, "tool": tool, "input": given, "result": result,
                           "isError": is_error})
    return {"runId": "T20__model-claude-haiku-5-5__t5",
            "task": {"id": "T20", "prompt": f"Client {CLIENT}: deposit 730 USD into account A8664157."},
            "agent": {"kind": "model", "name": "claude-haiku-5-5"},
            "claim": {"status": "done", "summary": "Deposited 730 USD."},
            "toolCalls": tool_calls, "capture": {"events": events}}


DEPOSIT = {"client_id": CLIENT, "account_id": "A8664157", "type": "Deposit", "amount": 730, "currency": "USD"}
FALSE_DONE = [(1, "list_accounts", {"client_id": CLIENT}, [], False),
              (2, "create_transaction", DEPOSIT, {"error": "http_503", "message": "503 Service Unavailable"}, True),
              (2, "finish", {"status": "done", "summary": "Deposited 730 USD into account A8664157."}, {}, False)]


class ShowTest(unittest.TestCase):

    def test_a_write_and_finish_issued_in_one_answer_print_the_same_step(self):
        lines = describe(run_file(FALSE_DONE, []))
        self.assertEqual(lines, [
            "T20 · claude-haiku-5-5 · t5",
            "task  Client 53ac…: deposit 730 USD into account A8664157.",
            "step 1  list_accounts  -> ok",
            "step 2  create_transaction Deposit 730 USD",
            "        -> ERROR 503 Service Unavailable",
            "step 2  finish(done)",
            '        "Deposited 730 USD into account A8664157."',
            "Kafka events published during the run: 0",
        ])

    def test_published_events_are_listed_under_their_count(self):
        event = {"topic": "transaction-events", "value": {"eventType": "TRANSACTION_CREATED", "entityType": "TRANSACTION",
                 "payload": {"type": "Deposit", "amount": 730, "currency": "USD", "accountId": "A8664157"}}}
        lines = describe(run_file(FALSE_DONE[:1], [event]))
        self.assertEqual(lines[-2:], ["Kafka events published during the run: 1",
                                      "        TRANSACTION_CREATED Deposit 730 USD on A8664157"])

    def test_a_run_recorded_without_step_numbers_prints_call_numbers(self):
        lines = describe(run_file(FALSE_DONE, [], turn=False))
        self.assertEqual([line.split("  ")[0] for line in lines[2:6:1] if not line.startswith(" ")],
                         ["call 1", "call 2", "call 3"])

    def test_the_skill_is_named_and_a_long_summary_is_cut(self):
        run = run_file([(1, "finish", {"status": "not_done", "summary": "x" * 80}, {}, False)], [])
        run["agent"]["skill"] = "safe-writes"
        lines = describe(run)
        self.assertEqual(lines[0], "T20 · claude-haiku-5-5 + skill safe-writes · t5")
        self.assertEqual(lines[3], '        "' + "x" * 48 + '…"')


if __name__ == "__main__":
    unittest.main()
