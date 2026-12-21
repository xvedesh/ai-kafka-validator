#!/usr/bin/env python3
"""Refresh the contract cases of the diagnosis-eval labeled set from current contract reports.

  ./mvnw -q compile exec:java -Dexec.mainClass=com.contract.ReplayGate \
      -Dexec.args="--check-labels src/test/resources/contract-replay/v1"      # writes target/event-contract/replay/*-report.json
  python scripts/contract/refresh_eval_contract_cases.py \
      --live-seeded-report target/event-contract/live/chain-<seeded-trace>-report.json

Only the failure text changes, never the label rule:
- `replay-<fixture>` cases take the `failureMessage` of that fixture's replay report (the same text the live step
  throws), and their label (category, contractReason, evidence) is copied from the fixture's own `expected` block,
  which was set by construction when the fixture was derived;
- `live-seeded-schema-drift` takes the `failureMessage` of the live seeded run whose capture became schema-drift.json.
Standard library only.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

SET = Path("src/test/resources/diagnosis-eval/v1/labeled-failures.json")
FIXTURES = Path("src/test/resources/contract-replay/v1")
REPLAY_REPORTS = Path("target/event-contract/replay")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--live-seeded-report", required=True, type=Path)
    args = parser.parse_args()

    labeled = json.loads(SET.read_text(encoding="utf-8"))
    for case in labeled["cases"]:
        if case["id"].startswith("replay-"):
            fixture_name = case["id"][len("replay-"):]
            fixture = json.loads((FIXTURES / f"{fixture_name}.json").read_text(encoding="utf-8"))
            report = json.loads((REPLAY_REPORTS / f"{fixture_name}-report.json").read_text(encoding="utf-8"))
            expected = fixture["expected"]
            case["error"] = "java.lang.AssertionError: " + report["failureMessage"]
            case["label"] = {"category": "EVENT_CONTRACT_VIOLATION", "contractReason": expected["reason"],
                             "evidence": expected["evidence"]}
            print(f"refreshed {case['id']} -> {expected['reason']} {expected['evidence']}")
        elif case["id"] == "live-seeded-schema-drift":
            report = json.loads(args.live_seeded_report.read_text(encoding="utf-8"))
            drift = json.loads((FIXTURES / "schema-drift.json").read_text(encoding="utf-8"))
            if report["verdict"]["traceIds"] != [drift["provenance"]["traceId"]]:
                raise SystemExit("the live seeded report is not the run recorded as schema-drift.json")
            case["error"] = "java.lang.AssertionError: " + report["failureMessage"]
            case["label"] = {"category": "EVENT_CONTRACT_VIOLATION", "contractReason": drift["expected"]["reason"],
                             "evidence": drift["expected"]["evidence"]}
            print(f"refreshed {case['id']} from live trace {drift['provenance']['traceId']}")
    SET.write_text(json.dumps(labeled, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
