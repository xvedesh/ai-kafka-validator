# Demo: event contract replay and trace evaluation

What this shows: an API that answers HTTP 201 can still publish a broken Kafka event. This framework catches it live
against a real broker. It replays the same capture offline for the same named reason. One W3C trace id ties the HTTP
request, the server span, the Kafka record and the report together.

Everything below was run locally on 2026-12-21: Windows 11, JDK 17, Node 24, `confluentinc/cp-kafka:7.6.1` from
`docker-compose.kafka.yml`, mock API on port 3300. The CI workflow runs the same commands but has not run on GitHub
yet. No model was called.

## 1. Start the broker and the mock API

```bash
docker compose -f docker-compose.kafka.yml up -d --wait --wait-timeout 240
cd server && npm ci && npm run reset-data && PORT=3300 KAFKA_BOOTSTRAP_SERVERS=localhost:9092 node index.js
curl -s http://localhost:3300/health
# {"status":"UP", ..., "eventSchemaVersion":"1.1",
#  "traceContext":{"propagation":"w3c-traceparent","semconvVersion":"1.30.0","sdk":"none (span-shaped JSON)"},
#  "seededFault":null}
```

## 2. Clean chain against the live broker

```bash
./mvnw test -Dtestng.suite.file=testng.xml -Dcucumber.filter.tags=@EventContract -DbaseURI=http://localhost:3300
```

The scenario posts a client, an account and a transaction, then patches the transaction amount. Each request
carries a child `traceparent` of one root trace. Recorded output from the full-suite run (34 of 34 scenarios passed):

```text
EVENT CONTRACT PASSED: CONTRACT_OK records=4 uniqueEvents=4 duplicatesTolerated=0 traceId=669ccd2fd3f01f8808aa9d9acc065968
669ccd2fd3f01f8808aa9d9acc065968: HTTP POST /transactions span=241cbb6eb096395a -> SERVER span=364220bd9ac847a4
  -> PRODUCER span=330d0643469fa0b1 (transaction-events/0@10 eventId=93d38b7c-e062-4bfc-88f3-7b353bd07f55)
  -> CONSUMER span=9f1577f10ba8d5ff (test capture consumer) -> report
```

**Where each link comes from:**

- **Mock API:** the SERVER and PRODUCER spans, the `traceresponse` header (it must name that SERVER span), and the
  Kafka `traceparent` header.
- **The test:** the CLIENT spans and the CONSUMER span. The test's capture consumer derives the CONSUMER span from the
  header it has just read. That shows the header was readable at consume time. It is not evidence from an
  independent consuming service, and it cannot fail by itself in a live run.

**What is stored:** the capture goes to `target/event-contract/live/chain-<traceId>.json` in replay format, with the
report next to it (`-report.json`, `-report.md`).

**Personal fields and the verdict:**

- The verdict is computed on the unmasked capture.
- The stored copy masks client personal fields with a per-capture salted HMAC. Equal values stay equal, so masking
  cannot hide a conflict.
- The step fails with `PERSONAL DATA MASK CHANGED THE VERDICT` if the masked copy evaluates differently.
- It writes the verdict signature into the capture's provenance.

## 3. The seeded fault: HTTP 201, wrong event schema

**The fault is test-only:**

- It exists only behind `--seeded-fault=transaction-amount-as-string` (or `SEEDED_EVENT_FAULT`).
- The server prints `[SEEDED FAULT ACTIVE]` when it is on.
- `npm start`, Docker and the normal suite never set it.

With the fault on, the API still returns the integer amount over HTTP, but the Kafka payload carries it as a string.

```bash
scripts/seeded-failure/schema-drift.sh --live
```

Recorded output:

```text
[seeded] offline replay of contract-replay/v1/schema-drift.json: failed as expected -> SCHEMA_VIOLATION on event=transaction-events/0@2 eventId=09cd1a6b-a659-47de-8450-7f678c1a542d pointer=/payload/amount expected=integer actual=string
[seeded] live @EventContract against the seeded server (real broker): failed as expected -> SCHEMA_VIOLATION on event=transaction-events/0@70 eventId=758fd8c5-d55a-433c-b30a-24ebb8d5f458 pointer=/payload/amount expected=integer actual=string
[seeded] offline replay of the live seeded capture target/event-contract/live/chain-9533bfb4c5a048b024ea5c4a261e8f2a.json: failed as expected -> SCHEMA_VIOLATION on event=transaction-events/0@70 eventId=758fd8c5-d55a-433c-b30a-24ebb8d5f458 pointer=/payload/amount expected=integer actual=string
[seeded] SEEDED FAULT DETECTED for the named reason SCHEMA_VIOLATION /payload/amount in every lane
```

**What that run shows:**

- **HTTP looked fine:** the calls returned `POST /transactions 201` and `PATCH /transactions/T8168490115 200`.
- **The event was wrong:** `transaction-events/0@70` carried `"amount": "8021"`.
- **The verdict:** the live failure lists two `SCHEMA_VIOLATION` findings and two `HTTP_EVENT_MISMATCH` findings.
  Schema violations rank first.
- **The script's own check:** it requires reason, event, pointer, expected and actual on the same
  `EVENT CONTRACT FAILED` line. It exits 0 only if every lane fails that way.

## 4. Offline replay of the named scenarios

```bash
./mvnw -q compile exec:java -Dexec.mainClass=com.contract.ReplayGate -Dexec.args="--check-labels src/test/resources/contract-replay/v1"
# [replay] 14 file(s), 0 label mismatch(es)
```

| Fixture | Origin | Declared semantics under test | Verdict |
|---|---|---|---|
| `clean-chain` | recorded live | every 2xx publishes its contract-valid event | PASS `CONTRACT_OK` |
| `schema-drift` | recorded live, seeded server | `payload.amount` is an integer | FAIL `SCHEMA_VIOLATION` `/payload/amount` |
| `missing-event` | clean minus the PATCH record | a 2xx write publishes its promised event | FAIL `MISSING_EVENT` |
| `two-writes-one-event` | a second PATCH 200, still one event | matching is one-to-one: one event cannot satisfy two writes | FAIL `MISSING_EVENT` |
| `unexpected-event` | a second TRANSACTION_PATCHED with a new eventId | each write claims exactly one event | FAIL `UNEXPECTED_EVENT` |
| `unsolicited-delete` | ACCOUNT_DELETED without a DELETE request | no event without a write that promised it | FAIL `UNEXPECTED_EVENT` |
| `duplicate-delivery` | clean plus an identical redelivery | at-least-once: same `eventId`, content and partition are deduplicated | PASS `DUPLICATE_DELIVERY_TOLERATED` |
| `duplicate-conflict` | same `eventId`, different amount | a redelivery must be identical | FAIL `DUPLICATE_CONFLICT` |
| `out-of-order-same-key` | PATCH placed before CREATED for one key | order holds per key within a partition | FAIL `OUT_OF_ORDER_PER_KEY` |
| `cross-key-interleaving` | records of different keys reordered, 2 s skew | cross-key order is not promised | PASS `CONTRACT_OK` |
| `chain-link-broken` | transaction currency changed to EUR | transaction currency equals the account currency | FAIL `CHAIN_LINK_BROKEN` |
| `timestamp-out-of-window` | every event stamped 1970-01-01 | an event is stamped inside its SERVER span +/- 5 s | FAIL `HTTP_EVENT_MISMATCH` `/timestamp` |
| `trace-context-broken` | Kafka `traceparent` header removed | trace context reaches the record | FAIL `TRACE_CONTEXT_BROKEN` |
| `spans-missing` | every span removed | one complete trace chain per 2xx, live and replay alike | FAIL `TRACE_CONTEXT_BROKEN` `spans` |

**How the fixtures are made and checked:**

- `scripts/contract/derive_replay_fixtures.py` makes the derived fixtures from the clean capture and records each
  edit in `provenance`.
- The evaluator receives only the capture.
- `--check-labels` fails when a label disagrees with the verdict. A test relabels `schema-drift` as a pass and
  expects exit 1.
- The two live-recorded fixtures must replay to the exact verdict signature the live step recorded.

## 5. Failure diagnosis on the seeded run

The Failure Analysis Agent runs after the failed live run and writes `target/failure-analysis.md`:

```text
- Failure category: `EVENT_CONTRACT_VIOLATION`
- Likely layer: `Kafka event contract (producer)`
- Contract reason: `SCHEMA_VIOLATION`
- Cited events: `transaction-events/0@70`, `transaction-events/0@71`
```

**The proposed fix:**

- It points at the producer (`server/kafkaPublisher.js`).
- It says not to relax the schema or the test.
- It gives the offline replay command for the capture.

## 6. Diagnosis eval

```bash
./mvnw -q compile exec:java -Dexec.mainClass=com.analysis.eval.DiagnosisEval
```

**The labeled set:** `src/test/resources/diagnosis-eval/v1/labeled-failures.json`, version 1, **n = 16**.

| Cases | Source |
|---|---|
| 7 | captured from live runs (mutants, seeded fault, stale event, wrong bootstrap, API down) |
| 5 | offline replay fixtures, rendered with the same failure message the live step throws |
| 4 | synthetic messages |

- Each label is the cause known by construction.
- Only 1 of the 6 contract cases is a live failure. The other 5 are replay output.

| System | Primary diagnosis | Cited event @1 | Contract reason |
|---|---|---|---|
| `naive-keyword`: one keyword table, first hit wins | 5/16 | 5/8 | 0/6 |
| `naive-keyword+contract`: same table with "event contract failed" checked first, reason read by one regex | 10/16 | 5/8 | 6/6 |
| `analyzer-pre-task2`: no contract rule, no event citation | 7/16 | 0/8 (by construction) | 0/6 |
| `analyzer-without-contract-rule`: citation on, contract string match off | 7/16 | 8/8 | 6/6 |
| `analyzer-shipped` | **13/16** | **8/8** | **6/6** |

**How to read it:**

- **The 13 vs 7 gap comes from one line.** It is a single string match on the evaluator's own
  `EVENT CONTRACT FAILED:` line. Compare with `analyzer-without-contract-rule`.
- **A keyword table gets most of the way.** With that one keyword it reaches 10/16.
- **The contract-reason score is parsing, not diagnosis.** Any system that reads that line gets 6/6.
- **What the analyzer adds over the keyword+contract baseline:**
  - error-first classification: stale event, wrong bootstrap, payload mismatch
  - cited `topic#key:TYPE` references: 8/8 vs 5/8
- **Keyword retrieval for the optional LLM summary is weak:** hit@3 is 1/15.
- **LLM lane: not run.** It is opt-in (`-Dfailure.llm.enabled=true`), never decides the category, and is pending the
  repository owner's approval for model spend.

**Limits:**

- The same author wrote the analyzer rules, the evaluator whose output they parse, and the labels, in the same change.
  The rules were not edited after the first scorecard. Even so, this is a regression check, not an estimate of
  accuracy on unseen failures.
- The three shipped-analyzer misses are left as follow-ups:
  - `delete-keeps-entity`
  - `bad-event-timestamp` (no rule for the freshness message)
  - a synthetic hidden-relationship case

## 7. What the traces are and are not

- **What they are:** W3C Trace Context (`traceparent`, `traceresponse`) propagation through HTTP and Kafka headers.
  Spans are span-shaped JSON using OpenTelemetry semantic-convention **v1.30.0** attribute names: SERVER, PRODUCER
  `send <topic>`, CONSUMER `process <topic>`.
- **What they are not:** this is not the OpenTelemetry SDK, and nothing is exported to a collector.
- **Strict headers:** `traceparent` must be lowercase W3C level 1. The mock API and the evaluator reject uppercase or
  padded values instead of normalizing them.
- **One trace:** every span is matched within the request's trace.
- **Privacy:** spans carry ids, routes, status codes and Kafka coordinates only. The live step fails with
  `TRACE PRIVACY VIOLATION` if any span attribute contains request data.
- **Newer conventions:** later semconv releases rename `messaging.system` and `messaging.kafka.*`. See the README
  version note.

## Clean up

```bash
docker compose -f docker-compose.kafka.yml down -v
```
