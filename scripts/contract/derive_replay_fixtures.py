#!/usr/bin/env python3
"""Build the versioned replay fixtures (contract-replay/v1) from two live captures.

  python scripts/contract/derive_replay_fixtures.py \
      --clean  target/event-contract/live/chain-<traceA>.json \
      --seeded target/event-contract/live/chain-<traceB>.json \
      --out    src/test/resources/contract-replay/v1

The clean and seeded captures are used as recorded (live local broker, personal fields already masked).
Every other fixture is a declared, deterministic edit of the clean capture; the edit is written into the
fixture's "provenance.derivation" field. The "expected" block is the label the replay suite checks; the
evaluator never reads it. Standard library only.
"""
from __future__ import annotations

import argparse
import copy
import json
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path

COMMON_SEMANTICS = {
    "delivery": "at-least-once; identical redelivery (same eventId, same content) is tolerated; idempotency key = eventId",
    "ordering": "guaranteed per key within one partition only; cross-key and cross-topic order is not asserted",
    "completeness": "every HTTP 2xx write claims exactly one event of the promised type for its key (one-to-one); "
                    "an event for a chain key that no write claims is unexpected",
    "agreement": "event payload equals the HTTP response; event timestamp inside the handling SERVER span +/- 5 s",
    "chain": "account.clientId = client; transaction.clientId = client; transaction.accountId = account; "
             "transaction.currency = account.currency",
    "trace": "one complete chain per 2xx write: HTTP request -> SERVER span (= traceresponse) -> PRODUCER span "
             "(Kafka header) -> CONSUMER span (recorded by the test's capture consumer), all in the request's trace",
}


def load(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def events_of(capture: dict, entity: str, event_type: str | None = None) -> list[dict]:
    topic = capture["topics"][entity]
    return sorted((e for e in capture["events"]
                   if e["topic"] == topic and (event_type is None or e["value"].get("eventType") == event_type)),
                  key=lambda e: e["offset"])


def ref(event: dict) -> str:
    return f'{event["topic"]}/{event["partition"]}@{event["offset"]}'


def keep_provenance(provenance: dict) -> dict:
    """Live provenance without anything machine-specific (no paths, no host names beyond localhost)."""
    allowed = ("source", "capturedAt", "baseURI", "bootstrapServers", "traceId", "startOffsets", "personalFields",
               "serverEventSchemaVersion", "serverSeededFault", "liveVerdictSignature")
    return {key: provenance[key] for key in allowed if key in provenance}


def fixture(scenario: str, description: str, semantics: str, provenance: dict, expected: dict,
            capture: dict, derivation: str | None = None) -> dict:
    prov = keep_provenance(provenance)
    if derivation:
        prov = {"source": "derived from the clean live capture (clean-chain.json)", "derivation": derivation,
                "cleanCaptureTraceId": provenance.get("traceId")}
    return {
        "fixtureVersion": "1",
        "scenario": scenario,
        "description": description,
        "domainSemantics": {**COMMON_SEMANTICS, "scenario": semantics},
        "provenance": prov,
        "expected": expected,
        "capture": capture,
    }


def derived_uuid(seed: str) -> str:
    """Deterministic id for derived records (name-based UUID), so regenerating gives identical fixtures."""
    return str(uuid.uuid5(uuid.NAMESPACE_URL, "ai-kafka-validator:contract-replay:" + seed))


def consumer_span_for(capture: dict, event: dict) -> dict | None:
    header = (event.get("headers") or {}).get("traceparent", "")
    parts = header.split("-")
    parent = parts[2] if len(parts) == 4 else None
    for span in capture["spans"]:
        if span.get("kind") == "CONSUMER" and span.get("parentSpanId") == parent:
            return span
    return None


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--clean", required=True, type=Path)
    parser.add_argument("--seeded", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()

    clean_file = load(args.clean)
    seeded_file = load(args.seeded)
    clean = clean_file["capture"]
    provenance = clean_file.get("provenance", {})
    out: dict[str, dict] = {}

    out["clean-chain"] = fixture(
        "clean-chain", "POST client, POST account, POST transaction, PATCH transaction amount; recorded live.",
        "the reference chain: four writes, four events, one trace",
        provenance, {"status": "PASS", "reason": "CONTRACT_OK", "evidence": []}, copy.deepcopy(clean))

    seeded = seeded_file["capture"]
    drift_event = events_of(seeded, "TRANSACTION", "TRANSACTION_CREATED")[0]
    out["schema-drift"] = fixture(
        "schema-drift",
        "Same chain recorded live against the server started with --seeded-fault=transaction-amount-as-string: "
        "HTTP answers 201/200 with an integer amount, the event carries the amount as a string.",
        "producer type drift inside v1 must fail even though every HTTP status is 2xx",
        seeded_file.get("provenance", {}),
        {"status": "FAIL", "reason": "SCHEMA_VIOLATION", "evidence": [ref(drift_event)], "pointer": "/payload/amount"},
        copy.deepcopy(seeded))

    capture = copy.deepcopy(clean)
    patched = events_of(capture, "TRANSACTION", "TRANSACTION_PATCHED")[0]
    capture["events"].remove(patched)
    out["missing-event"] = fixture(
        "missing-event", "The PATCH answered 200 but its TRANSACTION_PATCHED record never reached the topic.",
        "a 2xx write without its event is a lost update for every downstream consumer",
        provenance,
        {"status": "FAIL", "reason": "MISSING_EVENT",
         "evidence": [f'{patched["topic"]}#{patched["key"]}:TRANSACTION_PATCHED']},
        capture, derivation=f"removed record {ref(patched)} (TRANSACTION_PATCHED)")

    capture = copy.deepcopy(clean)
    created = events_of(capture, "TRANSACTION", "TRANSACTION_CREATED")[0]
    patched = events_of(capture, "TRANSACTION", "TRANSACTION_PATCHED")[0]
    original_ref = ref(created)
    redelivery = copy.deepcopy(created)
    redelivery["offset"] = created["offset"] + 1
    patched["offset"] = created["offset"] + 2
    capture["events"].insert(capture["events"].index(created) + 1, redelivery)
    span = consumer_span_for(capture, created)
    if span:
        extra = copy.deepcopy(span)
        extra["spanId"] = span["spanId"][:-4] + "d0d0"
        extra["attributes"]["messaging.kafka.offset"] = redelivery["offset"]
        capture["spans"].append(extra)
    out["duplicate-delivery"] = fixture(
        "duplicate-delivery",
        "A producer retry wrote TRANSACTION_CREATED twice (same eventId, same content) at consecutive offsets.",
        "allowed under at-least-once: consumers deduplicate by eventId, so the chain still passes",
        provenance, {"status": "PASS", "reason": "DUPLICATE_DELIVERY_TOLERATED", "evidence": [ref(redelivery)]},
        capture, derivation=f"copied {original_ref} to offset {redelivery['offset']}; "
                            f"TRANSACTION_PATCHED moved to offset {patched['offset']}")

    capture = copy.deepcopy(clean)
    created = events_of(capture, "TRANSACTION", "TRANSACTION_CREATED")[0]
    patched = events_of(capture, "TRANSACTION", "TRANSACTION_PATCHED")[0]
    created["offset"], patched["offset"] = patched["offset"], created["offset"]
    out["out-of-order-same-key"] = fixture(
        "out-of-order-same-key",
        "TRANSACTION_PATCHED landed before TRANSACTION_CREATED for the same key in the same partition.",
        "per-key order is the one ordering Kafka guarantees; breaking it corrupts every consumer's state",
        provenance,
        {"status": "FAIL", "reason": "OUT_OF_ORDER_PER_KEY", "evidence": [ref(created)], "pointer": "/eventType"},
        capture, derivation=f"swapped offsets of TRANSACTION_CREATED and TRANSACTION_PATCHED "
                            f"(CREATED now at {ref(created)})")

    capture = copy.deepcopy(clean)
    client_event = events_of(capture, "CLIENT")[0]
    account_event = events_of(capture, "ACCOUNT")[0]
    skewed = datetime.fromisoformat(account_event["value"]["timestamp"].replace("Z", "+00:00")) + timedelta(seconds=2)
    client_event["value"]["timestamp"] = (skewed.astimezone(timezone.utc)
                                          .isoformat(timespec="milliseconds").replace("+00:00", "Z"))
    capture["events"] = list(reversed(capture["events"]))
    out["cross-key-interleaving"] = fixture(
        "cross-key-interleaving",
        "Records arrive transaction-first across topics, and the client producer's clock runs 2 s ahead "
        "of the account producer.",
        "cross-key / cross-topic order is not a Kafka guarantee, so it is not asserted and the chain passes",
        provenance, {"status": "PASS", "reason": "CONTRACT_OK", "evidence": []},
        capture, derivation="reversed arrival order of all records; CLIENT_CREATED timestamp = ACCOUNT_CREATED + 2 s")

    capture = copy.deepcopy(clean)
    created = events_of(capture, "TRANSACTION", "TRANSACTION_CREATED")[0]
    patched = events_of(capture, "TRANSACTION", "TRANSACTION_PATCHED")[0]
    conflict = copy.deepcopy(created)
    conflict["offset"] = patched["offset"] + 1
    conflict["value"]["payload"]["amount"] = created["value"]["payload"]["amount"] + 1
    capture["events"].append(conflict)
    out["duplicate-conflict"] = fixture(
        "duplicate-conflict", "A second record reuses TRANSACTION_CREATED's eventId with a different amount.",
        "an eventId names one fact; reusing it for different content is not a redelivery and must fail",
        provenance,
        {"status": "FAIL", "reason": "DUPLICATE_CONFLICT", "evidence": [ref(conflict)], "pointer": "/payload/amount"},
        capture, derivation=f"appended {ref(conflict)} with the eventId of {ref(created)} and amount + 1")

    capture = copy.deepcopy(clean)
    account_event = events_of(capture, "ACCOUNT")[0]
    account_event["headers"].pop("traceparent", None)
    out["trace-context-broken"] = fixture(
        "trace-context-broken", "The account record was published without its traceparent header.",
        "without the header a consumer starts a new trace and the HTTP request can no longer be tied to the event",
        provenance,
        {"status": "FAIL", "reason": "TRACE_CONTEXT_BROKEN", "evidence": [ref(account_event)],
         "pointer": "header:traceparent"},
        capture, derivation=f"removed the traceparent header from {ref(account_event)}")

    capture = copy.deepcopy(clean)
    tx_event = events_of(capture, "TRANSACTION")[0]
    for event in events_of(capture, "TRANSACTION"):
        event["value"]["payload"]["currency"] = "EUR"
    for outcome in capture["http"]:
        if outcome["entityType"] == "TRANSACTION" and isinstance(outcome.get("responseBody"), dict):
            outcome["responseBody"]["currency"] = "EUR"
    out["chain-link-broken"] = fixture(
        "chain-link-broken",
        "The transaction was booked in EUR on a USD account; HTTP responses and events agree with each other.",
        "a transaction must use its account's currency; schema-valid and HTTP-consistent is not enough",
        provenance,
        {"status": "FAIL", "reason": "CHAIN_LINK_BROKEN", "evidence": [ref(tx_event)], "pointer": "/payload/currency"},
        capture, derivation="set currency=EUR on both transaction HTTP responses and both transaction events")

    capture = copy.deepcopy(clean)
    patched = events_of(capture, "TRANSACTION", "TRANSACTION_PATCHED")[0]
    extra = copy.deepcopy(patched)
    extra["offset"] = max(e["offset"] for e in events_of(capture, "TRANSACTION")) + 1
    extra["value"]["eventId"] = derived_uuid("unexpected-event")
    capture["events"].append(extra)
    out["unexpected-event"] = fixture(
        "unexpected-event",
        "A second TRANSACTION_PATCHED with a new eventId appeared for the key, but only one PATCH was answered.",
        "each write claims exactly one event; a new eventId is a second fact, not a redelivery, and no write promised it",
        provenance,
        {"status": "FAIL", "reason": "UNEXPECTED_EVENT", "evidence": [ref(extra)], "pointer": "/eventType"},
        capture, derivation=f"appended a copy of {ref(patched)} at offset {extra['offset']} with a new eventId")

    capture = copy.deepcopy(clean)
    account_event = events_of(capture, "ACCOUNT")[0]
    deleted = copy.deepcopy(account_event)
    deleted["offset"] = max(e["offset"] for e in events_of(capture, "ACCOUNT")) + 1
    deleted["value"]["eventId"] = derived_uuid("unsolicited-delete")
    deleted["value"]["eventType"] = "ACCOUNT_DELETED"
    deleted["value"].pop("payload", None)
    capture["events"].append(deleted)
    out["unsolicited-delete"] = fixture(
        "unsolicited-delete",
        "An ACCOUNT_DELETED for the chain's account was published although no DELETE request was made.",
        "an event that no HTTP write asked for is a phantom state change for every consumer",
        provenance,
        {"status": "FAIL", "reason": "UNEXPECTED_EVENT", "evidence": [ref(deleted)], "pointer": "/eventType"},
        capture, derivation=f"appended a schema-valid ACCOUNT_DELETED (no payload) at {ref(deleted)} with a new eventId")

    capture = copy.deepcopy(clean)
    patches = [h for h in capture["http"] if h["method"] == "PATCH"]
    second = copy.deepcopy(patches[0])
    trace_id = second["requestTraceparent"].split("-")[1]
    second["step"] = "patch transaction amount (second write)"
    second["requestTraceparent"] = f"00-{trace_id}-{derived_uuid('second-patch-client').replace('-', '')[:16]}-01"
    second["responseTraceresponse"] = f"00-{trace_id}-{derived_uuid('second-patch-server').replace('-', '')[:16]}-01"
    capture["http"].append(second)
    patched = events_of(capture, "TRANSACTION", "TRANSACTION_PATCHED")[0]
    out["two-writes-one-event"] = fixture(
        "two-writes-one-event",
        "Two PATCH requests were answered 200, but only one TRANSACTION_PATCHED was published.",
        "matching is one-to-one: one event cannot satisfy two writes, so the second write is missing its event",
        provenance,
        {"status": "FAIL", "reason": "MISSING_EVENT",
         "evidence": [f'{patched["topic"]}#{patched["key"]}:TRANSACTION_PATCHED']},
        capture, derivation="appended a second PATCH 200 outcome (same body, new client and server span ids) with no event")

    capture = copy.deepcopy(clean)
    for event in capture["events"]:
        event["value"]["timestamp"] = "1970-01-01T00:00:00.000Z"
    first = events_of(capture, "CLIENT")[0]  # the first write of the chain is checked first
    out["timestamp-out-of-window"] = fixture(
        "timestamp-out-of-window",
        "Every event is stamped 1970-01-01T00:00:00Z: schema-valid, equal per key, but not when the write happened.",
        "the producer stamps an event while its SERVER span is open, on the same clock; epoch dates are a producer bug",
        provenance,
        {"status": "FAIL", "reason": "HTTP_EVENT_MISMATCH", "evidence": [ref(first)], "pointer": "/timestamp"},
        capture, derivation="set every record's timestamp to 1970-01-01T00:00:00.000Z")

    capture = copy.deepcopy(clean)
    capture["spans"] = []
    first = events_of(capture, "CLIENT")[0]
    out["spans-missing"] = fixture(
        "spans-missing",
        "The capture has every record and header but no spans.",
        "replay and live share one rule: a 2xx write passes only with one complete HTTP -> SERVER -> PRODUCER -> CONSUMER chain",
        provenance,
        {"status": "FAIL", "reason": "TRACE_CONTEXT_BROKEN", "evidence": [ref(first)], "pointer": "spans"},
        capture, derivation="removed every span")

    args.out.mkdir(parents=True, exist_ok=True)
    for name, content in out.items():
        (args.out / f"{name}.json").write_text(json.dumps(content, indent=2) + "\n", encoding="utf-8")
        print(f"wrote {name}.json expected={content['expected']['status']}/{content['expected']['reason']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
