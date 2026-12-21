#!/usr/bin/env python3
"""Summarize runner output into a small, commit-friendly JSON file.

Counts come from runner artifacts only (never from grepping sources):
  * Cucumber JSON (target/cucumber.json)          -> scenarios / steps by status
  * TestNG results (target/surefire-reports/testng-results.xml) -> test methods by status
  * JaCoCo CSV files (optional, --jacoco label=path) -> line / branch counters

Usage:
  python scripts/quality/summarize_results.py --label after-e2e \
      --cucumber target/cucumber.json \
      --testng target/surefire-reports/testng-results.xml \
      --jacoco main=target/site/jacoco/jacoco.csv \
      --out docs/quality/artifacts/after/e2e-summary.json

Stdlib only, so it runs on any CI image with Python 3.8+.
"""
from __future__ import annotations

import argparse
import collections
import csv
import json
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def display_path(path: Path) -> str:
    """Path as stored in committed evidence: repo-relative, never an absolute machine path.

    Inputs outside the working directory (for example lane archives in a scratch folder) are written as
    <outside-repo>/<last three path parts>, so summaries never carry user names or temp directories.
    """
    resolved = path.resolve()
    try:
        return resolved.relative_to(Path.cwd().resolve()).as_posix()
    except ValueError:
        return "<outside-repo>/" + "/".join(resolved.parts[-3:])


def summarize_cucumber(path: Path) -> dict:
    features = json.loads(path.read_text(encoding="utf-8"))
    scenario_counts: collections.Counter = collections.Counter()
    step_counts: collections.Counter = collections.Counter()
    per_feature = {}
    failed = []
    for feature in features:
        uri = feature.get("uri", "")
        feature_counts: collections.Counter = collections.Counter()
        for element in feature.get("elements", []):
            if element.get("type") != "scenario":
                continue
            statuses = [step.get("result", {}).get("status", "unknown") for step in element.get("steps", [])]
            for hook in element.get("before", []) + element.get("after", []):
                if hook.get("result", {}).get("status") == "failed":
                    statuses.append("failed")
            if statuses and all(status == "passed" for status in statuses):
                status = "passed"
            elif "failed" in statuses:
                status = "failed"
            elif "undefined" in statuses or "pending" in statuses or "ambiguous" in statuses:
                status = "undefined_or_pending"
            else:
                status = "skipped"
            scenario_counts[status] += 1
            feature_counts[status] += 1
            for step_status in statuses:
                step_counts[step_status] += 1
            if status == "failed":
                failed_step = next(
                    (step for step in element.get("steps", []) if step.get("result", {}).get("status") == "failed"),
                    None,
                )
                message = (failed_step or {}).get("result", {}).get("error_message", "")
                failed.append({
                    "feature": uri,
                    "scenario": element.get("name"),
                    "line": element.get("line"),
                    "failedStep": (failed_step or {}).get("name"),
                    "errorFirstLine": message.strip().splitlines()[0][:400] if message.strip() else "",
                })
        per_feature[uri] = dict(feature_counts)
    return {
        "source": display_path(path),
        "scenarios": dict(scenario_counts),
        "scenariosTotal": sum(scenario_counts.values()),
        "steps": dict(step_counts),
        "perFeature": per_feature,
        "failedScenarios": failed,
    }


def summarize_testng(path: Path) -> dict:
    root = ET.parse(path).getroot()
    counts = {key: int(root.attrib.get(key, 0)) for key in ("total", "passed", "failed", "skipped", "ignored")}
    per_class: dict = collections.defaultdict(collections.Counter)
    failures = []
    for clazz in root.iter("class"):
        name = clazz.attrib.get("name", "")
        for method in clazz.iter("test-method"):
            if method.attrib.get("is-config") == "true":
                continue
            status = method.attrib.get("status", "UNKNOWN")
            per_class[name][status] += 1
            if status == "FAIL":
                message = ""
                exception = method.find("exception")
                if exception is not None:
                    msg = exception.find("message")
                    if msg is not None and msg.text:
                        message = msg.text.strip().splitlines()[0][:400]
                failures.append({"class": name, "method": method.attrib.get("name"), "message": message})
    return {
        "source": display_path(path),
        "counts": counts,
        "perClass": {name: dict(counter) for name, counter in sorted(per_class.items())},
        "failures": failures,
    }


def summarize_jacoco(path: Path, exclude: "re.Pattern | None" = None) -> dict:
    totals = [0, 0, 0, 0]
    per_package: dict = collections.defaultdict(lambda: [0, 0, 0, 0])
    excluded = []
    with path.open(encoding="utf-8") as handle:
        for row in csv.DictReader(handle):
            qualified = f"{row['PACKAGE']}.{row['CLASS']}"
            if exclude is not None and exclude.search(qualified):
                excluded.append(qualified)
                continue
            values = [int(row["LINE_MISSED"]), int(row["LINE_COVERED"]),
                      int(row["BRANCH_MISSED"]), int(row["BRANCH_COVERED"])]
            for index, value in enumerate(values):
                totals[index] += value
                per_package[row["PACKAGE"]][index] += value

    def block(values):
        lines = values[0] + values[1]
        branches = values[2] + values[3]
        return {
            "linesCovered": values[1], "linesTotal": lines,
            "linePct": round(100.0 * values[1] / lines, 1) if lines else None,
            "branchesCovered": values[3], "branchesTotal": branches,
            "branchPct": round(100.0 * values[3] / branches, 1) if branches else None,
        }

    return {
        "source": display_path(path),
        "excludedClasses": len(excluded),
        "excludePattern": exclude.pattern if exclude is not None else None,
        "total": block(totals),
        "perPackage": {name: block(values) for name, values in sorted(per_package.items())},
    }


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--label", required=True)
    parser.add_argument("--cucumber", type=Path)
    parser.add_argument("--testng", type=Path)
    parser.add_argument("--jacoco", action="append", default=[], help="label=path/to/jacoco.csv")
    parser.add_argument("--jacoco-exclude", action="append", default=[],
                        help="label=REGEX of PACKAGE.CLASS rows to drop from that report's denominator")
    parser.add_argument("--note", action="append", default=[])
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args(argv)

    summary: dict = {"label": args.label, "notes": args.note}
    if args.cucumber:
        summary["cucumber"] = summarize_cucumber(args.cucumber) if args.cucumber.exists() else {"missing": str(args.cucumber)}
    if args.testng:
        summary["testng"] = summarize_testng(args.testng) if args.testng.exists() else {"missing": str(args.testng)}
    coverage = {}
    excludes = {}
    for item in args.jacoco_exclude:
        name, _, pattern = item.partition("=")
        excludes[name] = re.compile(pattern)
    for item in args.jacoco:
        name, _, raw_path = item.partition("=")
        jacoco_path = Path(raw_path)
        coverage[name] = summarize_jacoco(jacoco_path, excludes.get(name)) if jacoco_path.exists() else {"missing": raw_path}
    if coverage:
        summary["jacoco"] = coverage

    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {args.out}")
    if "cucumber" in summary and "scenarios" in summary["cucumber"]:
        print(f"cucumber scenarios: {summary['cucumber']['scenarios']} steps: {summary['cucumber']['steps']}")
    if "testng" in summary and "counts" in summary["testng"]:
        print(f"testng: {summary['testng']['counts']}")
    for name, block in coverage.items():
        if "total" in block:
            total = block["total"]
            print(f"jacoco[{name}]: lines {total['linesCovered']}/{total['linesTotal']} ({total['linePct']}%), "
                  f"branches {total['branchesCovered']}/{total['branchesTotal']} ({total['branchPct']}%)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
