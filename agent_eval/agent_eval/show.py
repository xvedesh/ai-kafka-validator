"""Print a recorded run in plain form: the task, each tool call, the agent's claim and the Kafka events.

    python -m agent_eval.show <run file> [<run file> ...]

A "step" is one model answer. Calls printed with the same step number were issued together in that answer, so
the model had not seen the result of the first when it issued the second. Runs recorded before the step number
was logged print "call N" instead. This only prints what the run file holds; it does not grade.
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path
from typing import Any

_UUID = re.compile(r"\b([0-9a-f]{4})[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b")
_QUOTE = 48


def _short(text: str) -> str:
    """Synthetic client ids are UUIDs; keep the first four characters so a line stays readable."""
    return _UUID.sub(lambda match: match.group(1) + "…", text)


def _call_text(call: dict[str, Any]) -> str:
    tool, given = call["tool"], call.get("input") or {}
    if tool == "finish":
        return f"finish({given.get('status', '?')})"
    if tool == "create_transaction":
        return f"{tool} {given.get('type')} {given.get('amount')} {given.get('currency')}"
    if tool == "open_account":
        return f"{tool} {given.get('type')} {given.get('currency')}"
    if tool == "update_transaction_amount":
        return f"{tool} {given.get('transaction_id')} to {given.get('amount')}"
    if tool == "delete_transaction":
        return f"{tool} {given.get('transaction_id')}"
    return tool


def _error_text(result: Any) -> str:
    if isinstance(result, dict):
        return str(result.get("message") or result.get("error") or "error")
    return str(result)


def _event_text(record: dict[str, Any]) -> str:
    value = record.get("value") or {}
    payload = value.get("payload") or {}
    text = str(value.get("eventType"))
    if value.get("entityType") == "TRANSACTION" and "amount" in payload:
        text += f" {payload.get('type')} {payload.get('amount')} {payload.get('currency')} on {payload.get('accountId')}"
    elif value.get("entityType") == "ACCOUNT":
        text += f" {payload.get('type')} {payload.get('currency')} {payload.get('id')}"
    return text


def describe(run: dict[str, Any]) -> list[str]:
    """The lines printed for one run file."""
    task, agent, claim = run["task"], run["agent"], run.get("claim") or {}
    name = agent.get("name", "?") + (f" + skill {agent['skill']}" if agent.get("skill") else "")
    lines = [f"{task['id']} · {name} · {run['runId'].rsplit('__', 1)[-1]}", "task  " + _short(task["prompt"])]
    for call in run.get("toolCalls") or []:
        label = f"step {call['turn']}" if call.get("turn") is not None else f"call {call['n']}"
        text = f"{label}  {_call_text(call)}"
        if call["tool"] == "finish":
            summary = _short(str((call.get("input") or {}).get("summary", ""))).replace("\n", " ")
            lines.append(text)
            lines.append(f'        "{summary[:_QUOTE]}{"…" if len(summary) > _QUOTE else ""}"')
        elif call.get("isError"):
            lines.append(text)
            lines.append(f"        -> ERROR {_error_text(call.get('result'))}")
        else:
            lines.append(text + "  -> ok")
    if not claim:
        lines.append("no claim: the agent never called finish")
    events = (run.get("capture") or {}).get("events") or []
    lines.append(f"Kafka events published during the run: {len(events)}")
    lines.extend("        " + _event_text(record) for record in events)
    return lines


def main(argv: list[str] | None = None) -> int:
    paths = list(sys.argv[1:] if argv is None else argv)
    if not paths:
        print(__doc__.strip().splitlines()[2].strip(), file=sys.stderr)
        return 2
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    for index, path in enumerate(paths):
        if index:
            print()
        print("\n".join(describe(json.loads(Path(path).read_text(encoding="utf-8")))))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
