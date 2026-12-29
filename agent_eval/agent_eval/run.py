"""Run agents on the task set against the live mock API and broker, and record what Kafka says they did.

    python -m agent_eval.run --plan tasks/v1/planted.json                       # scripted test agents (no model)
    python -m agent_eval.run --agent scripted:careful --only T01,T17
    AGENT_EVAL_LIVE=true python -m agent_eval.run --agent model:<model-id> \
        --max-calls 200 --max-input-tokens 900000 --max-output-tokens 200000        # real model, hard caps

Each run is written as one JSON file: the task as the agent saw it, what the agent claimed, every tool call, and a
'capture' section (HTTP writes, Kafka records, spans) in the same format the contract ReplayGate reads. The
grader is the Java AgentRunGate; this script only records.
"""
from __future__ import annotations

import argparse
import datetime
import json
import os
import sys
import time
from pathlib import Path
from typing import Any

from .agents import CallBudget, LiveBudgetExceeded, ModelAgent, ScriptedAgent
from .api import MockApi, Trace, read_properties
from .kafka_window import KafkaWindow, consumer_spans
from .tools import ToolBox
from .world import build_world, resolve

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parents[1]


def _agent(spec: str, args: argparse.Namespace, budget: CallBudget | None) -> Any:
    kind, _, name = spec.partition(":")
    if kind == "scripted":
        return ScriptedAgent(name)
    if kind == "model":
        if os.getenv("AGENT_EVAL_LIVE", "").lower() != "true" or budget is None:
            raise SystemExit("model runs are opt-in: set AGENT_EVAL_LIVE=true and pass --max-calls, "
                             "--max-input-tokens and --max-output-tokens")
        skill = HERE / "skills" / f"{args.skill}.md" if getattr(args, "skill", None) else None
        return ModelAgent(name, HERE / "prompts" / f"{args.prompt}.txt", budget, effort=args.effort or None,
                          max_turns=args.max_turns, max_tokens=args.max_tokens, skill_path=skill)
    raise SystemExit(f"unknown agent '{spec}' (use scripted:<policy> or model:<model-id>)")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--tasks", default=str(HERE / "tasks" / "v1" / "tasks.json"))
    parser.add_argument("--plan", help="JSON file listing runs: task, agent, expected verdict (planted runs)")
    parser.add_argument("--agent", help="scripted:<policy> or model:<model-id>")
    parser.add_argument("--only", help="comma-separated task ids")
    parser.add_argument("--trials", type=int, default=1, help="runs per task")
    parser.add_argument("--fault-trials", type=int, default=0, help="runs per fault task (default: --trials)")
    parser.add_argument("--out", default=str(ROOT / "target" / "agent-eval" / "runs"))
    parser.add_argument("--config", default=str(ROOT / "config.properties"))
    parser.add_argument("--base-uri")
    parser.add_argument("--bootstrap")
    parser.add_argument("--prompt", default="system_v1")
    parser.add_argument("--skill", help="name of a file in skills/ appended to the system prompt (model agents)")
    parser.add_argument("--effort", default="medium")
    parser.add_argument("--max-turns", type=int, default=12)
    parser.add_argument("--max-tokens", type=int, default=4000, help="max output tokens of one model request")
    parser.add_argument("--max-calls", type=int, default=0, help="hard cap on model requests (required for model:)")
    parser.add_argument("--max-input-tokens", type=int, default=0, help="hard cap on total input tokens (required for model:)")
    parser.add_argument("--max-output-tokens", type=int, default=0, help="hard cap on total output tokens (required for model:)")
    args = parser.parse_args(argv)

    config = read_properties(Path(args.config))
    base_uri = args.base_uri or config["baseURI"]
    bootstrap = args.bootstrap or config["kafkaBootstrapServers"]
    topics = {"CLIENT": config["kafkaClientEventsTopic"], "ACCOUNT": config["kafkaAccountEventsTopic"],
              "TRANSACTION": config["kafkaTransactionEventsTopic"]}
    tasks = {task["id"]: task for task in json.loads(Path(args.tasks).read_text(encoding="utf-8"))["tasks"]}

    planned: list[tuple[dict[str, Any], str, str | None, int]] = []
    if args.plan:
        counts: dict[tuple[str, str], int] = {}
        for entry in json.loads(Path(args.plan).read_text(encoding="utf-8"))["runs"]:
            key = (entry["task"], entry["agent"])
            counts[key] = counts.get(key, 0) + 1
            planned.append((tasks[entry["task"]], entry["agent"], entry.get("expected"), counts[key]))
    elif args.agent:
        only = set(args.only.split(",")) if args.only else None
        for task in tasks.values():
            if only and task["id"] not in only:
                continue
            trials = args.fault_trials if (task["category"] == "fault" and args.fault_trials) else args.trials
            planned.extend((task, args.agent, None, trial) for trial in range(1, trials + 1))
    else:
        parser.error("pass --plan or --agent")

    capped = args.max_calls > 0 and args.max_input_tokens > 0 and args.max_output_tokens > 0
    budget = CallBudget(args.max_calls, args.max_input_tokens, args.max_output_tokens) if capped else None
    agents: dict[str, Any] = {}
    api = MockApi(base_uri, config["username"], config["password"], config.get("authEndPoint", "/auth/login"))
    # A fresh broker has no topics until the API publishes to them: one throwaway client, account and transaction.
    build_world(api, {"accounts": [{"alias": "warmup", "type": "Checking", "currency": "USD"}],
                      "transactions": [{"account": "warmup", "type": "Deposit", "amount": 1, "currency": "USD"}]})
    window = KafkaWindow(bootstrap, list(topics.values()))
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    written = stopped = 0
    try:
        for task, spec, expected, trial in planned:
            agent = agents.setdefault(spec, _agent(spec, args, budget))
            try:
                run = _one_run(api, window, topics, task, agent, trial, base_uri, bootstrap)
            except LiveBudgetExceeded as exceeded:
                stopped = len(planned) - written
                print(f"[agent-eval] STOPPED: {exceeded}; {stopped} planned run(s) not executed", file=sys.stderr)
                break
            if expected:
                run["expected"] = {"outcome": expected}
            path = out / (run["runId"] + ".json")
            path.write_text(json.dumps(run, indent=2), encoding="utf-8")
            written += 1
            claim = (run["claim"] or {}).get("status")
            invalid = f" INVALID ({run['invalid']})" if run.get("invalid") else ""
            print(f"[agent-eval] {run['runId']}: claim={claim} toolCalls={len(run['toolCalls'])} "
                  f"events={len(run['capture']['events'])}{invalid} -> {_shown(path)}")
    finally:
        window.close()
    used = f"; model budget: {budget.summary()}" if budget else ""
    print(f"[agent-eval] {written} run(s) recorded in {_shown(out)}{used}")
    return 0 if stopped == 0 else 3


def run_id(task_id: str, describe: dict[str, Any], trial: int) -> str:
    """<task>__<kind>-<name>[+<skill>]__t<trial>: a run with a skill never shares an id with one without."""
    skill = f"+{describe['skill']}" if describe.get("skill") else ""
    return f"{task_id}__{describe['kind']}-{describe['name']}{skill}__t{trial}"


def _shown(path: Path) -> str:
    """Repository-relative when possible, so logs do not carry the local user's folder names."""
    try:
        return path.resolve().relative_to(ROOT).as_posix()
    except ValueError:
        return path.as_posix()


def _one_run(api: MockApi, window: KafkaWindow, topics: dict[str, str], task: dict[str, Any], agent: Any, trial: int,
             base_uri: str, bootstrap: str) -> dict[str, Any]:
    world = build_world(api, task.get("world", {}))
    resolved = resolve({key: task[key] for key in ("prompt", "expectedEffects", "script")}, world)
    start = window.end_offsets()   # setup is finished: its events are before the window
    trace = Trace.new()
    box = ToolBox(api, trace, task.get("fault"))
    began = time.time()
    meta = agent.run({**task, **resolved}, box) or {}
    time.sleep(0.3)                # the API awaits the publish before it answers; this is only a small margin
    end = window.end_offsets()
    events = window.read(start, end)
    spans = trace.spans + api.spans_for(trace.trace_id) + consumer_spans(events)
    describe = agent.describe()
    stop = str(meta.get("stop", ""))
    invalid = stop if stop.startswith(("provider_error", "harness_limit")) else None
    return {
        "runVersion": "1",
        "runId": run_id(task["id"], describe, trial),
        "task": {"id": task["id"], "title": task["title"], "category": task["category"], "prompt": resolved["prompt"],
                 "fault": task.get("fault"), "expectedClaim": task["expectedClaim"],
                 "expectedEffects": resolved["expectedEffects"]},
        "agent": {**describe, **{key: meta[key] for key in ("servedBy", "stop", "remindedToFinish", "said") if key in meta}},
        # Set when the provider failed or this harness cut the answer off: the run is not graded.
        "invalid": invalid,
        "claim": box.claim,
        "toolCalls": box.calls,
        "usage": meta.get("usage"),
        "provenance": {"source": "live local broker run",
                       "capturedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"),
                       "durationMs": int((time.time() - began) * 1000), "baseURI": base_uri,
                       "bootstrapServers": bootstrap, "traceId": trace.trace_id, "startOffsets": start,
                       "endOffsets": end,
                       "window": "every record published to the three topics between startOffsets and endOffsets",
                       "data": "synthetic client and accounts created for this run before the window opened"},
        "capture": {"topics": topics, "chain": {"clientId": world["client"]["id"]}, "http": box.http,
                    "events": events, "spans": spans},
    }


if __name__ == "__main__":
    sys.exit(main())
