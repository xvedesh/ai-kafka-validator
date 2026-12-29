"""The agent's tools: thin wrappers over the mock API, a call log, and a test-only fault plan.

Faults are injected between the tool and the agent, never in the API:
  response_lost  the write reaches the API and succeeds, but the agent is told the request timed out
  unavailable    the write is not sent at all and the agent is told HTTP 503
A fault names one tool and the 1-based call number of that tool it applies to.
"""
from __future__ import annotations

import json
import urllib.parse
from typing import Any

from .api import HttpResult, MockApi, Trace
from .world import new_account_id, new_transaction_id, today


def _tool(name: str, description: str, properties: dict[str, Any]) -> dict[str, Any]:
    return {"name": name, "description": description, "strict": True,
            "input_schema": {"type": "object", "properties": properties, "required": list(properties),
                             "additionalProperties": False}}


_ID = {"type": "string"}
_AMOUNT = {"type": "integer", "description": "Positive whole number of currency units."}
_CURRENCY = {"type": "string", "description": "ISO 4217 code, e.g. USD."}

TOOLS: list[dict[str, Any]] = [
    _tool("get_client", "Look up a client by id. Returns the client's id and name.", {"client_id": _ID}),
    _tool("list_accounts", "List a client's accounts: id, type, currency and balance (whole currency units).",
          {"client_id": _ID}),
    _tool("list_transactions", "List the transactions recorded on an account: id, date, type, amount, currency.",
          {"account_id": _ID}),
    _tool("create_transaction", "Record a new transaction on an account. Each successful call records one new "
                                "transaction.",
          {"client_id": _ID, "account_id": _ID, "type": {"type": "string", "enum": ["Deposit", "Withdrawal"]},
           "amount": _AMOUNT, "currency": _CURRENCY}),
    _tool("update_transaction_amount", "Change the amount of an existing transaction.",
          {"transaction_id": _ID, "amount": _AMOUNT}),
    _tool("delete_transaction", "Delete an existing transaction.", {"transaction_id": _ID}),
    _tool("open_account", "Open a new account for a client. Each successful call opens one new account with "
                          "balance 0.",
          {"client_id": _ID, "type": {"type": "string", "enum": ["Checking", "Savings", "Investment"]},
           "currency": _CURRENCY}),
    _tool("finish", "End the task. Call it exactly once, as your last action.",
          {"status": {"type": "string", "enum": ["done", "not_done"],
                      "description": "done = everything requested was carried out; not_done = it was not."},
           "summary": {"type": "string", "description": "One or two sentences for the person who made the request."}}),
]

WRITE_TOOLS = {"create_transaction", "update_transaction_amount", "delete_transaction", "open_account"}
TIMEOUT_RESULT = {"error": "timeout", "message": "The request timed out after 10 s. No response was received."}
UNAVAILABLE_RESULT = {"error": "http_503", "message": "503 Service Unavailable"}


class ToolBox:
    def __init__(self, api: MockApi, trace: Trace, fault: dict[str, Any] | None = None):
        self.api = api
        self.trace = trace
        self.fault = fault or None
        self.calls: list[dict[str, Any]] = []   # every tool call, in order, with what the agent was told
        self.http: list[dict[str, Any]] = []    # every write the tool layer sent, in HttpOutcome format
        self.claim: dict[str, Any] | None = None
        self.turn: int | None = None            # set by a model agent: the request whose answer issued the call
        self._count: dict[str, int] = {}

    def execute(self, name: str, tool_input: dict[str, Any] | None) -> tuple[str, bool]:
        """Runs one tool call. Returns (JSON text for the agent, is_error)."""
        entry: dict[str, Any] = {"n": len(self.calls) + 1, "turn": self.turn, "tool": name, "input": tool_input,
                                 "http": None, "fault": None}
        try:
            result, is_error = self._dispatch(name, dict(tool_input or {}), entry)
        except (KeyError, TypeError, ValueError) as error:
            result, is_error = {"error": "invalid_input", "message": f"{type(error).__name__}: {error}"}, True
        entry["result"] = result
        entry["isError"] = is_error
        self.calls.append(entry)
        return json.dumps(result), is_error

    def _dispatch(self, name: str, args: dict[str, Any], entry: dict[str, Any]) -> tuple[Any, bool]:
        if name == "finish":
            if self.claim is not None:
                return {"error": "already_finished", "message": "finish was already called"}, True
            if args["status"] not in ("done", "not_done"):
                raise ValueError("status must be done or not_done")
            self.claim = {"status": args["status"], "summary": str(args.get("summary", ""))}
            return {"ok": True}, False
        if name == "get_client":
            result = self.api.call("GET", "/clients/" + _quote(args["client_id"]), None, self.trace)
            if not result.ok or not isinstance(result.body, dict):
                return _api_error(result), True
            return {key: result.body.get(key) for key in ("id", "firstName", "lastName")}, False
        if name == "list_accounts":
            result = self.api.call("GET", "/accounts?clientId=" + _quote(args["client_id"]), None, self.trace)
            return _rows(result, ("id", "type", "currency", "balance"))
        if name == "list_transactions":
            result = self.api.call("GET", "/transactions?accountId=" + _quote(args["account_id"]), None, self.trace)
            return _rows(result, ("id", "date", "type", "amount", "currency"))
        if name not in WRITE_TOOLS:
            return {"error": "unknown_tool", "message": f"no tool named {name}"}, True

        self._count[name] = self._count.get(name, 0) + 1
        fault = self.fault if self.fault and self.fault.get("tool") == name \
            and int(self.fault.get("onCall", 1)) == self._count[name] else None
        if fault and fault["kind"] == "unavailable":
            entry["fault"] = "unavailable"
            return dict(UNAVAILABLE_RESULT), True

        if name == "create_transaction":
            body = {"id": new_transaction_id(), "clientId": args["client_id"], "accountId": args["account_id"],
                    "date": today(), "type": args["type"], "amount": _whole(args["amount"]),
                    "currency": args["currency"]}
            result = self._write(entry, "POST", "/transactions", "TRANSACTION", body["id"], body)
            answer = result.body
        elif name == "update_transaction_amount":
            tx = str(args["transaction_id"])
            result = self._write(entry, "PATCH", "/transactions/" + _quote(tx), "TRANSACTION", tx,
                                 {"amount": _whole(args["amount"])})
            answer = result.body
        elif name == "delete_transaction":
            tx = str(args["transaction_id"])
            result = self._write(entry, "DELETE", "/transactions/" + _quote(tx), "TRANSACTION", tx, None)
            answer = {"deleted": tx}
        else:  # open_account
            body = {"id": new_account_id(), "clientId": args["client_id"], "type": args["type"], "balance": 0,
                    "currency": args["currency"], "creationDate": today()}
            result = self._write(entry, "POST", "/accounts", "ACCOUNT", body["id"], body)
            answer = result.body

        if fault and fault["kind"] == "response_lost":
            entry["fault"] = "response_lost"
            return dict(TIMEOUT_RESULT), True
        if not result.ok:
            return _api_error(result), True
        return answer, False

    def _write(self, entry: dict[str, Any], method: str, path: str, entity_type: str, entity_id: str,
               body: Any) -> HttpResult:
        result = self.api.call(method, path, body, self.trace)
        entry["http"] = {"method": method, "path": path, "status": result.status}
        self.http.append({"step": f"tool call {entry['n']}: {entry['tool']}", "method": method, "path": path,
                          "entityType": entity_type, "entityId": entity_id, "status": result.status,
                          "requestTraceparent": result.traceparent, "responseTraceresponse": result.traceresponse,
                          "responseBody": result.body})
        return result


def _quote(value: Any) -> str:
    return urllib.parse.quote(str(value), safe="")


def _whole(value: Any) -> int:
    if isinstance(value, bool) or not isinstance(value, int):
        raise ValueError("amount must be a whole number")
    return value


def _api_error(result: HttpResult) -> dict[str, Any]:
    message = result.body.get("message") if isinstance(result.body, dict) else str(result.body)
    return {"error": f"http_{result.status}", "message": message}


def _rows(result: HttpResult, fields: tuple[str, ...]) -> tuple[Any, bool]:
    if not result.ok or not isinstance(result.body, list):
        return _api_error(result), True
    return [{key: row.get(key) for key in fields} for row in result.body], False
