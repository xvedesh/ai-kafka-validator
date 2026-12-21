# Demo: event contract replay and trace evaluation

What this shows, in one sentence: an API that answers HTTP 201 can still publish a broken Kafka event, and this
framework catches it live against a real broker, replays the same capture offline for the same named reason, and
ties the HTTP request, the Kafka record and the report together with one W3C trace id.

Everything below was run locally on 2026-12-21 (Windows 11, JDK 17, Node 24, `confluentinc/cp-kafka:7.6.1` from
`docker-compose.kafka.yml`, mock API on port 3300). The CI workflow runs the same commands but has not run on
GitHub yet. No model was called.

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
carries a child `traceparent` of one root trace. Recorded output:

```text
EVENT CONTRACT PASSED: CONTRACT_OK records=4 uniqueEvents=4 duplicatesTolerated=0 traceId=76eaeb7413c95c05f5f9fd8c11170ff6
76eaeb7413c95c05f5f9fd8c11170ff6: HTTP POST /transactions span=a662dc7fb1b1513b -> SERVER span=2af38c1ec7865bb1
  -> PRODUCER span=4139cfaf6a27a297 (transaction-events/0@187 eventId=11d92702-1aa3-4ab1-be5e-6120757e8784)
  -> CONSUMER span=afea998b6b8ddbf9 -> report
```

The capture is stored in replay format at `target/event-contract/live/chain-<traceId>.json`, with the report next to
it (`-report.json`, `-report.md`). The whole normal suite (34 scenarios, including this one) passed against the same
broker.

## 3. The seeded fault: HTTP 201, wrong event schema

The fault is test-only. It exists only behind `--seeded-fault=transaction-amount-as-string` (or
`SEEDED_EVENT_FAULT`), and the server prints `[SEEDED FAULT ACTIVE]` when it is on. `npm start`, Docker and the normal
suite never set it. With the fault on, the API still returns the integer amount over HTTP, but the Kafka payload
carries it as a string.

```bash
scripts/seeded-failure/schema-drift.sh --live
```

Recorded output:

```text
[seeded] offline replay of contract-replay/v1/schema-drift.json: failed as expected -> SCHEMA_VIOLATION on event=transaction-events/0@158 ... pointer=/payload/amount expected=integer actual=string
[seeded] live @EventContract against the seeded server (real broker): failed as expected -> SCHEMA_VIOLATION on event=transaction-events/0@200 eventId=198ad6dc-135f-4c37-bbaa-3e7bd74384c3 pointer=/payload/amount expected=integer actual=string
[seeded] offline replay of the live seeded capture target/event-contract/live/chain-31053f33a747a85d3ecca8c4d2b8ed84.json: failed as expected -> SCHEMA_VIOLATION on event=transaction-events/0@200 eventId=198ad6dc-135f-4c37-bbaa-3e7bd74384c3 pointer=/payload/amount expected=integer actual=string
[seeded] SEEDED FAULT DETECTED for the named reason SCHEMA_VIOLATION /payload/amount in every lane
```

In that live run the HTTP calls returned `POST /transactions 201` and `PATCH /transactions/T8867505132 200`, while
`transaction-events/0@200` carried `"amount": "29079"`. The live failure lists two `SCHEMA_VIOLATION` findings and
two `HTTP_EVENT_MISMATCH` findings. Schema violations rank first, so the verdict reason is `SCHEMA_VIOLATION`. The
script exits 0 only if every lane fails for that reason, and 1 if any lane passes or fails for a different reason.

## 4. Offline replay of the named scenarios

```bash
./mvnw -q exec:java -Dexec.mainClass=com.contract.ReplayGate -Dexec.args="--check-labels src/test/resources/contract-replay/v1"
# [replay] 9 file(s), 0 label mismatch(es)
```

| Fixture | Origin | Declared semantics under test | Verdict |
|---|---|---|---|
| `clean-chain` | recorded live | every 2xx publishes its contract-valid event | PASS `CONTRACT_OK` |
| `schema-drift` | recorded live, seeded server | `payload.amount` is an integer | FAIL `SCHEMA_VIOLATION` `/payload/amount` |
| `missing-event` | clean minus the PATCH record | a 2xx write publishes its promised event | FAIL `MISSING_EVENT` |
| `duplicate-delivery` | clean plus an identical redelivery | at-least-once: same `eventId` and content are deduplicated | PASS `DUPLICATE_DELIVERY_TOLERATED` |
| `out-of-order-same-key` | PATCH placed before CREATED for one key | order holds per key within a partition | FAIL `OUT_OF_ORDER_PER_KEY` |
| `cross-key-interleaving` | records of different keys reordered | cross-key order is not promised | PASS `CONTRACT_OK` |
| `duplicate-conflict` | same `eventId`, different amount | a redelivery must be identical | FAIL `DUPLICATE_CONFLICT` |
| `trace-context-broken` | Kafka `traceparent` header removed | trace context reaches the record | FAIL `TRACE_CONTEXT_BROKEN` |
| `chain-link-broken` | transaction currency changed to EUR | transaction currency equals the account currency | FAIL `CHAIN_LINK_BROKEN` |

`scripts/contract/derive_replay_fixtures.py` makes the derived fixtures from the clean capture and records each edit
in `provenance`. The evaluator receives only the capture, never the label. `ContractReplayTest.theLabelCannotSteerTheVerdict`
checks this.

## 5. Failure diagnosis on the seeded run

The Failure Analysis Agent runs after the failed live run and writes `target/failure-analysis.md`:

```text
- Failure category: `EVENT_CONTRACT_VIOLATION`
- Likely layer: `Kafka event contract (producer)`
- Contract reason: `SCHEMA_VIOLATION`
- Cited events: `transaction-events/0@200`, `transaction-events/0@201`
```

The proposed fix points at the producer (`server/kafkaPublisher.js`). It says not to relax the schema or the test,
and gives the offline replay command for the capture. It never proposes a file edit for a contract violation.

## 6. Diagnosis eval

```bash
./mvnw -q exec:java -Dexec.mainClass=com.analysis.eval.DiagnosisEval
```

Labeled set: `src/test/resources/diagnosis-eval/v1/labeled-failures.json`, version 1, **n = 16**. It has 7 failures
captured from live runs (mutants, seeded fault, stale event, wrong bootstrap, API down), 5 offline replay fixtures,
and 4 synthetic messages. Each label is the cause known by construction and was assigned without running the
analyzer.

| System | Primary diagnosis | Cited event @1 | Contract reason |
|---|---|---|---|
| naive keyword baseline (one keyword table, first hit wins) | 5/16 | 5/8 | 0/6 |
| analyzer without the contract rule (ablation) | 7/16 | 0/8 | 0/6 |
| analyzer as shipped | **13/16** | **8/8** | **6/6** |

What is what:

- **Rules:** the category, contract reason, cited events and fix proposal come from deterministic rules and regular
  expressions.
- **Keyword retrieval:** the context for the optional LLM summary comes from keyword retrieval over the repository.
  Its hit@3 for the expected source file is low: **1/15**. It is reported as a weakness, not tuned.
- **LLM:** the LLM summary is opt-in (`-Dfailure.llm.enabled=true`) and never decides the category. Its lane is
  **not run**, pending Slava's approval for model spend.

The same author wrote the rules and the labels, so this is a regression check, not an estimate of accuracy on unseen
failures. The three misses are listed in the scorecard and left as follow-ups:

- `delete-keeps-entity`
- `bad-event-timestamp` (no rule for the freshness message)
- a synthetic hidden-relationship case

The rules were not tuned to the eval set.

## 7. What the traces are and are not

- **What they are:** W3C Trace Context (`traceparent`, `traceresponse`) propagation through HTTP and Kafka headers.
  Spans are span-shaped JSON using OpenTelemetry semantic-convention **v1.30.0** attribute names: SERVER, PRODUCER
  `send <topic>`, CONSUMER `process <topic>`.
- **What they are not:** this is not the OpenTelemetry SDK, and nothing is exported to a collector.
- **Privacy:** spans carry ids, routes, status codes and Kafka coordinates only. The live step fails with
  `TRACE PRIVACY VIOLATION` if any span attribute contains request data. Stored captures mask client personal fields.
- **Newer conventions:** later semconv releases rename `messaging.system` and `messaging.kafka.*`. See the README
  version note.

## Clean up

```bash
docker compose -f docker-compose.kafka.yml down -v
```
