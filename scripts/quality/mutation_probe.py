#!/usr/bin/env python3
"""Create a temporary, mutated copy of the mock server to prove test effectiveness.

Each mutant is a small, named behavioural fault in server code. A test suite that
still passes against a mutant has a coverage hole for that behaviour; a suite that
fails for the expected reason "kills" the mutant. The repository's own server/
directory is never modified: the mutant is written to a fresh temp directory and
started from there with NODE_PATH pointing at server/node_modules.

Usage:
  python scripts/quality/mutation_probe.py --list
  python scripts/quality/mutation_probe.py --mutant delete-keeps-entity --out <dir>
then start it (PORT must not be 3000 on shared machines):
  NODE_PATH=server/node_modules PORT=3300 node <dir>/index.js

These mutants are audit probes only. They are not part of the normal suite or CI.
"""
from __future__ import annotations

import argparse
import shutil
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
SERVER = REPO / "server"

# name -> (description, [(file, old, new, expected_count)])
MUTANTS = {
    "delete-keeps-entity": (
        "DELETE routes answer 200 and publish *_DELETED but leave the entity persisted.",
        [
            ("index.js", "getClientCollection().remove({ id: req.params.id }).write();",
             "/* mutant: entity kept */", 1),
            ("index.js", "getCollection(collectionName).remove({ id: req.params.id }).write();",
             "/* mutant: entity kept */", 1),
        ],
    ),
    "bad-event-timestamp": (
        "Every Kafka event carries the epoch timestamp 1970-01-01T00:00:00.000Z instead of the publish time.",
        [
            ("kafkaPublisher.js", "timestamp: new Date().toISOString()",
             "timestamp: new Date(0).toISOString()", 2),
        ],
    ),
    "skip-patch-put-events": (
        "ACCOUNT PATCH, PORTFOLIO PUT and TRANSACTION PATCH answer 200 but publish nothing.",
        [
            ("index.js",
             "await publishEntityEvent(topic, patchedEventType, entityType, entityId, patchedEntity",
             "if (entityType === 'PORTFOLIO') await publishEntityEvent(topic, patchedEventType, entityType, entityId, patchedEntity",
             1),
            ("index.js",
             "await publishEntityEvent(topic, updatedEventType, entityType, entityId, updatedEntity",
             "if (entityType !== 'PORTFOLIO') await publishEntityEvent(topic, updatedEventType, entityType, entityId, updatedEntity",
             1),
        ],
    ),
}


def build(mutant: str, out_dir: Path) -> Path:
    description, edits = MUTANTS[mutant]
    if out_dir.exists():
        shutil.rmtree(out_dir)
    shutil.copytree(SERVER, out_dir, ignore=shutil.ignore_patterns("node_modules", "clients.json"))
    shutil.copyfile(SERVER / "seed-data.json", out_dir / "clients.json")
    for file_name, old, new, expected in edits:
        path = out_dir / file_name
        text = path.read_text(encoding="utf-8")
        found = text.count(old)
        if found != expected:
            raise SystemExit(f"mutant {mutant}: expected {expected} occurrence(s) of {old!r} in {file_name}, found {found}")
        path.write_text(text.replace(old, new), encoding="utf-8")
    (out_dir / "MUTANT.txt").write_text(f"{mutant}: {description}\n", encoding="utf-8")
    return out_dir


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--list", action="store_true")
    parser.add_argument("--mutant", choices=sorted(MUTANTS))
    parser.add_argument("--out", type=Path)
    args = parser.parse_args(argv)
    if args.list or not args.mutant:
        for name, (description, _) in MUTANTS.items():
            print(f"{name}: {description}")
        return 0
    if not args.out:
        parser.error("--out is required with --mutant")
    path = build(args.mutant, args.out)
    print(f"mutant {args.mutant} written to {path}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
