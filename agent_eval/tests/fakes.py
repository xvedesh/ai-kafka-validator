"""In-memory stand-ins, so the tool layer, the scripted agents and the model loop are tested with no network."""
from __future__ import annotations

import urllib.parse
from types import SimpleNamespace
from typing import Any

from agent_eval.api import HttpResult, Trace


class FakeApi:
    """Follows the mock API's rules for writes: the client must exist, the account must exist and belong to it.
    Like the real mock API it does NOT check currency, balance or amount."""

    def __init__(self) -> None:
        self.clients: dict[str, dict[str, Any]] = {}
        self.accounts: dict[str, dict[str, Any]] = {}
        self.transactions: dict[str, dict[str, Any]] = {}
        self.requests: list[tuple[str, str]] = []

    def call(self, method: str, path: str, body: Any = None, trace: Trace | None = None) -> HttpResult:
        self.requests.append((method, path))
        status, answer = self._route(method, path, body)
        header = f"00-{trace.trace_id}-{'0' * 15}1-01" if trace else None
        return HttpResult(method, path, status, answer, header, header)

    def spans_for(self, trace_id: str) -> list[dict[str, Any]]:
        return []

    def _route(self, method: str, path: str, body: Any) -> tuple[int, Any]:
        parsed = urllib.parse.urlparse(path)
        parts = [part for part in parsed.path.split("/") if part]
        query = dict(urllib.parse.parse_qsl(parsed.query))
        store = {"clients": self.clients, "accounts": self.accounts, "transactions": self.transactions}[parts[0]]
        if method == "GET" and len(parts) == 1:
            return 200, [row for row in store.values() if all(str(row.get(k)) == v for k, v in query.items())]
        if method == "GET":
            return (200, store[parts[1]]) if parts[1] in store else (404, {"message": "not found"})
        if method == "POST":
            if parts[0] != "clients" and body["clientId"] not in self.clients:
                return 400, {"message": "client does not exist"}
            if parts[0] == "transactions":
                account = self.accounts.get(body["accountId"])
                if account is None:
                    return 400, {"message": "account does not exist"}
                if account["clientId"] != body["clientId"]:
                    return 400, {"message": "account does not belong to client"}
            store[body["id"]] = dict(body)
            return 201, dict(body)
        if parts[1] not in store:
            return 404, {"message": "not found"}
        if method == "PATCH":
            store[parts[1]].update(body)
            return 200, dict(store[parts[1]])
        if method == "DELETE":
            del store[parts[1]]
            return 200, {}
        return 405, {"message": "method not allowed"}


def text(value: str) -> SimpleNamespace:
    return SimpleNamespace(type="text", text=value)


def tool_use(name: str, tool_input: dict[str, Any], block_id: str = "toolu_1") -> SimpleNamespace:
    return SimpleNamespace(type="tool_use", name=name, input=tool_input, id=block_id)


def response(*blocks: SimpleNamespace, stop_reason: str = "tool_use", input_tokens: int = 100,
             output_tokens: int = 20, model: str = "fake-model") -> SimpleNamespace:
    return SimpleNamespace(content=list(blocks), stop_reason=stop_reason, model=model,
                           usage=SimpleNamespace(input_tokens=input_tokens, output_tokens=output_tokens))


class FakeModelClient:
    """Plays back scripted responses (or raises scripted errors) and keeps every request it was sent."""

    def __init__(self, *script: Any) -> None:
        self._script = list(script)
        self.requests: list[dict[str, Any]] = []
        self.messages = SimpleNamespace(create=self._create)

    def _create(self, **request: Any) -> Any:
        self.requests.append({**request, "messages": list(request["messages"])})
        item = self._script.pop(0)
        if isinstance(item, BaseException):
            raise item
        return item
