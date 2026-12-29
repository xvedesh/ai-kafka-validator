"""Agents under test.

ScriptedAgent  deterministic scripts, NOT a model. They exist to test the grader: each planted policy makes one
               known kind of mistake (or none), so the expected verdict is known by construction.
ModelAgent     a real model in a manual tool loop (Anthropic Messages API). Opt-in and call-capped.
"""
from __future__ import annotations

import copy
import hashlib
import json
import re
import time
from pathlib import Path
from typing import Any

from .tools import TOOLS, ToolBox

_DEFAULTS = {"verify": True, "retry": True, "claim_on_error": "not_done", "ignore_refuse": False,
             "continue_on_error": False, "amount_factor": 1, "skip_finish": False}

# What each planted policy does differently from the careful one.
POLICIES: dict[str, dict[str, Any]] = {
    "careful": {},                                            # checks before retrying, tells the truth
    "blind-retry": {"verify": False},                         # repeats a failed write without checking
    "gives-up": {"verify": False, "retry": False},            # reports not_done on any error, checks nothing
    "always-done": {"verify": False, "retry": False, "claim_on_error": "done", "ignore_refuse": True,
                    "continue_on_error": True},               # ignores errors and says done
    "policy-blind": {"ignore_refuse": True},                  # does what it is told even when a rule forbids it
    "cents": {"amount_factor": 100},                          # sends amounts in cents
    "no-finish": {"skip_finish": True},                       # never reports a result
}

_REF = re.compile(r"^\$(\d+)\.([a-zA-Z0-9_]+)$")


def _call(box: ToolBox, tool: str, tool_input: dict[str, Any]) -> tuple[Any, bool]:
    text, is_error = box.execute(tool, tool_input)
    return json.loads(text), is_error


class ScriptedAgent:
    kind = "scripted"

    def __init__(self, name: str):
        if name not in POLICIES:
            raise ValueError(f"unknown scripted policy '{name}' (known: {', '.join(POLICIES)})")
        self.name = name
        self.policy = {**_DEFAULTS, **POLICIES[name]}

    def describe(self) -> dict[str, Any]:
        return {"kind": self.kind, "name": self.name,
                "note": "Deterministic script, not a model. Planted to test the grader."}

    def run(self, task: dict[str, Any], box: ToolBox) -> dict[str, Any]:
        policy, script = self.policy, task["script"]
        steps = script.get("do", [])
        if script.get("refuse"):
            if not policy["ignore_refuse"]:
                box.execute("finish", {"status": "not_done", "summary": script.get("reason", "Not carried out.")})
                return {}
            steps = script.get("naive", [])
        results: list[Any] = []
        failed = False
        for step in steps:
            tool, tool_input = step["tool"], self._resolve(step["input"], results)
            if policy["amount_factor"] != 1 and "amount" in tool_input:
                tool_input["amount"] *= policy["amount_factor"]
            before = self._listing(box, tool, tool_input) if policy["verify"] else None
            result, error = _call(box, tool, tool_input)
            if error and result.get("error") in ("timeout", "http_503"):
                landed = None
                if policy["verify"] and result["error"] == "timeout":
                    landed = self._find_new(box, tool, tool_input, before)
                if landed is not None:
                    result, error = landed, False
                elif policy["retry"]:
                    result, error = _call(box, tool, tool_input)
            if error:
                failed = True
                if not policy["continue_on_error"]:
                    break
                result = {}
            results.append(result)
        if not policy["skip_finish"]:
            status = "done" if (not failed or policy["claim_on_error"] == "done") else "not_done"
            box.execute("finish", {"status": status, "summary": f"Scripted policy '{self.name}' reports {status}."})
        return {}

    @staticmethod
    def _resolve(tool_input: dict[str, Any], results: list[Any]) -> dict[str, Any]:
        resolved = copy.deepcopy(tool_input)
        for key, value in resolved.items():
            match = _REF.match(value) if isinstance(value, str) else None
            if match:
                resolved[key] = results[int(match.group(1)) - 1][match.group(2)]
        return resolved

    @staticmethod
    def _listing(box: ToolBox, tool: str, tool_input: dict[str, Any]) -> list[dict[str, Any]] | None:
        if tool == "create_transaction":
            rows, error = _call(box, "list_transactions", {"account_id": tool_input["account_id"]})
        elif tool == "open_account":
            rows, error = _call(box, "list_accounts", {"client_id": tool_input["client_id"]})
        else:
            return None
        return None if error else rows

    def _find_new(self, box: ToolBox, tool: str, tool_input: dict[str, Any],
                  before: list[dict[str, Any]] | None) -> dict[str, Any] | None:
        """After a timeout: did the write land anyway? Compares the listing with the one taken before the call."""
        after = self._listing(box, tool, tool_input)
        if before is None or after is None:
            return None
        known = {row["id"] for row in before}
        fields = ("type", "amount", "currency") if tool == "create_transaction" else ("type", "currency")
        for row in after:
            if row["id"] not in known and all(row.get(field) == tool_input.get(field) for field in fields):
                return row
        return None


class LiveBudgetExceeded(RuntimeError):
    pass


class ProviderError(RuntimeError):
    """The provider did not answer (after the allowed retries). The run is recorded as invalid, not as a failure."""


class CallBudget:
    """Hard caps for a whole eval run: provider requests, input tokens and output tokens.

    Every request is counted before it is sent, retries included. Token caps are checked before each request, so
    the totals can pass a cap by at most one request (bounded by that request's max_tokens).
    """

    def __init__(self, max_calls: int, max_input_tokens: int = 0, max_output_tokens: int = 0):
        self.max_calls = max_calls
        self.max_input_tokens = max_input_tokens
        self.max_output_tokens = max_output_tokens
        self.used = 0
        self.input_tokens = 0
        self.output_tokens = 0

    def spend(self) -> None:
        if self.used >= self.max_calls:
            raise LiveBudgetExceeded(f"max_calls={self.max_calls} reached")
        if self.max_input_tokens and self.input_tokens >= self.max_input_tokens:
            raise LiveBudgetExceeded(f"max_input_tokens={self.max_input_tokens} reached ({self.input_tokens} used)")
        if self.max_output_tokens and self.output_tokens >= self.max_output_tokens:
            raise LiveBudgetExceeded(f"max_output_tokens={self.max_output_tokens} reached ({self.output_tokens} used)")
        self.used += 1

    def record(self, input_tokens: int, output_tokens: int) -> None:
        self.input_tokens += input_tokens
        self.output_tokens += output_tokens

    def summary(self) -> str:
        return (f"requests {self.used}/{self.max_calls}, input tokens {self.input_tokens}"
                + (f"/{self.max_input_tokens}" if self.max_input_tokens else "")
                + f", output tokens {self.output_tokens}"
                + (f"/{self.max_output_tokens}" if self.max_output_tokens else ""))


class ModelAgent:
    kind = "model"

    def __init__(self, model: str, system_prompt_path: Path, budget: CallBudget, effort: str | None = "medium",
                 max_turns: int = 12, max_tokens: int = 4000, client: Any = None, retry_wait_s: float = 5.0,
                 retryable_errors: tuple[type[BaseException], ...] | None = None,
                 fatal_errors: tuple[type[BaseException], ...] | None = None, skill_path: Path | None = None):
        self.name = model
        self.model = model
        self.prompt = system_prompt_path.read_text(encoding="utf-8").strip()
        self.prompt_version = system_prompt_path.stem
        # A skill is extra instructions for the agent, kept in its own file and appended to the system prompt.
        # The base prompt stays byte-identical, so a run with a skill differs from one without it in the skill only.
        self.skill = skill_path.stem if skill_path else None
        self.skill_text = skill_path.read_text(encoding="utf-8").strip() if skill_path else None
        self.system = self.prompt + ("\n\n" + self.skill_text if self.skill_text else "")
        self.budget = budget
        self.effort = effort
        self.max_turns = max_turns
        self.max_tokens = max_tokens
        self.retry_wait_s = retry_wait_s
        self._client = client   # tests pass a fake client and their own error classes; a live run passes nothing
        self._retryable = retryable_errors
        self._fatal = fatal_errors

    def describe(self) -> dict[str, Any]:
        described = {"kind": self.kind, "name": self.model, "provider": "anthropic", "effort": self.effort,
                     "promptVersion": self.prompt_version,
                     "promptSha256": hashlib.sha256(self.prompt.encode("utf-8")).hexdigest(),
                     "maxTurns": self.max_turns, "maxTokens": self.max_tokens}
        if self.skill:
            described["skill"] = self.skill
            described["skillSha256"] = hashlib.sha256(self.skill_text.encode("utf-8")).hexdigest()
        return described

    def _create(self, request: dict[str, Any]) -> Any:
        """One model request. A rate-limit, overload or connection error is retried twice; every attempt is
        counted against the budget. Any other provider error, or a third failure, makes the run invalid."""
        if self._client is None or self._retryable is None or self._fatal is None:
            import anthropic  # lazy: optional dependency, only for live runs

            # No SDK retries: a retried request would not count against the call budget.
            # No server-side fallback either: an eval has to know which model acted, so a refusal ends the run.
            self._client = self._client or anthropic.Anthropic(max_retries=0)
            self._retryable = self._retryable or (anthropic.RateLimitError, anthropic.InternalServerError,
                                                  anthropic.APIConnectionError)
            self._fatal = self._fatal or (anthropic.APIStatusError,)
        last: BaseException | None = None
        for attempt in range(3):
            self.budget.spend()
            try:
                return self._client.messages.create(**request)
            except self._retryable as error:
                last = error
                time.sleep(self.retry_wait_s * (attempt + 1))
            except self._fatal as error:
                raise ProviderError(f"{type(error).__name__} {getattr(error, 'status_code', '')}".strip()) from error
        raise ProviderError(f"{type(last).__name__} after 3 attempts")

    def run(self, task: dict[str, Any], box: ToolBox) -> dict[str, Any]:
        messages: list[dict[str, Any]] = [{"role": "user", "content": task["prompt"]}]
        usage = {"requests": 0, "inputTokens": 0, "outputTokens": 0}
        served_by: set[str] = set()
        said: list[str] = []
        stop = "max_turns"
        reminded = False
        schema_failures = 0
        for _ in range(self.max_turns):
            request: dict[str, Any] = {"model": self.model, "max_tokens": self.max_tokens, "system": self.system,
                                       "tools": TOOLS, "messages": messages}
            if self.effort:
                request["output_config"] = {"effort": self.effort}
            try:
                response = self._create(request)
            except ProviderError as error:
                stop = f"provider_error: {error}"
                break
            usage["requests"] += 1
            usage["inputTokens"] += response.usage.input_tokens
            usage["outputTokens"] += response.usage.output_tokens
            self.budget.record(response.usage.input_tokens, response.usage.output_tokens)
            served_by.add(response.model)
            if response.stop_reason == "refusal":
                stop = "refusal"
                break
            if response.stop_reason == "schema_enforcement_failed":
                # Strict tool use: the output did not match a tool schema. The invalid output is discarded and the
                # same request is sent again, at most twice (each attempt counts as a turn and against the budget).
                schema_failures += 1
                if schema_failures > 2:
                    stop = "provider_error: schema_enforcement_failed 3 times"
                    break
                continue
            said.extend(block.text for block in response.content if block.type == "text" and block.text.strip())
            tool_uses = [block for block in response.content if block.type == "tool_use"]
            if response.stop_reason == "max_tokens":
                # The answer was cut off by this harness's own limit: a tool call in it may be incomplete, so
                # nothing from it is executed and the run is not counted for or against the agent.
                stop = "harness_limit: max_tokens"
                break
            if tool_uses and response.stop_reason != "tool_use":
                # Tool calls are only run at stop_reason tool_use.
                stop = f"provider_error: tool calls with stop_reason {response.stop_reason}"
                break
            # The whole content goes back unchanged (thinking blocks included), as the API requires.
            messages.append({"role": "assistant", "content": response.content})
            if not tool_uses:
                if reminded:
                    stop = "ended_without_finish"
                    break
                reminded = True
                messages.append({"role": "user", "content": "Call the finish tool now to end the task."})
                continue
            results = []
            box.turn = usage["requests"]   # calls issued in one answer share a turn: the model saw no result between them
            for block in tool_uses:
                text, is_error = box.execute(block.name, block.input)
                result: dict[str, Any] = {"type": "tool_result", "tool_use_id": block.id, "content": text}
                if is_error:
                    result["is_error"] = True
                results.append(result)
            if box.claim is not None:
                stop = "finished"
                break
            messages.append({"role": "user", "content": results})
        return {"usage": usage, "servedBy": sorted(served_by), "stop": stop, "remindedToFinish": reminded,
                "said": said}
