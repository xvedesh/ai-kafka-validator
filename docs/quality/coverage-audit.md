# Coverage and integrity audit (Task 1)

Scope: what the existing suites actually prove, where they did not, and the repairs made before any new
feature work. Task 2 (event contract replay and trace evaluation) is reported separately in
[`docs/demo/DEMO.md`](../demo/DEMO.md) and the README.

| Item | Value |
|---|---|
| Repository | https://github.com/xvedesh/ai-kafka-validator |
| Baseline commit | `65ba12c850d1` (`main`, equal to `origin/main` on 2026-12-21) |
| Audit branch | `feature/event-contract-replay` |
| Date | 2026-12-21 |
| Environment | Windows 11 Pro, JDK 17.0.11 (JetBrains Runtime) via `JAVA_HOME`, Maven 3.9.9 through `./mvnw`, Node 24.13, Python 3.14.2, Docker Desktop 29.10.2 |
| Broker | `confluentinc/cp-kafka:7.6.1` started from the repo's `docker-compose.kafka.yml` (`--wait`, healthy in about 62 s) on `localhost:9092` |
| Mock API | `server/` on port **3300** (port 3000 is reserved for other sandboxes on this machine) |
| Model credentials | `OPENAI_API_KEY` was removed from every test process (`env -u OPENAI_API_KEY`). No live model call was made. |

All results below are **local** runs. Nothing here is remote CI: the workflow in `.github/workflows/ci.yml`
is added and validated locally (YAML parsed; every command it runs was run locally), but it has not run on GitHub.

## 1. Commands run and exit codes

Baseline commands ran on the unmodified baseline code. The baseline server hard-codes `listen(3000)`, so for
the baseline run only it was started with an out-of-repo preload shim that redirects that one call to 3300
(the shim is not in the repository; the repaired server takes `PORT` instead).

| # | Command | Lane | Exit | Result (from runner output) |
|---|---|---|---|---|
| B1 | `./mvnw -B -DskipTests clean test-compile` | build | 0 | 21 main + 32 test sources compiled |
| B2 | `docker compose -f docker-compose.kafka.yml up -d --wait --wait-timeout 240` | infra | 0 | broker healthy |
| B3 | `./mvnw -B test -Dtestng.suite.file=testng.xml -DbaseURI=http://localhost:3300 -DkafkaBootstrapServers=localhost:9092` | E2E, live broker | 0 | 30 run, 30 passed (cucumber.json: 30 scenarios, 211 steps passed) |
| B4 | B3 plus `org.jacoco:jacoco-maven-plugin:0.8.12:prepare-agent ... :report` (no pom change) | E2E + coverage | 0 | 30/30 again (second run, no flakes) |
| B5 | `./mvnw -B test -Dtestng.suite.file=testng-rerun.xml` | rerun | 0 | 0 tests (empty `target/rerun.txt`) |
| B6 | B3 against 3 server mutants (`scripts/quality/mutation_probe.py`) | E2E vs mutant | 0, 0, 0 | 30/30 green against every mutant: **all 3 survived** |
| B7 | `ConsumerFreshnessIT` against the baseline consumer logic | Kafka IT | 1 | 3 run, 3 failed (stale events matched) |
| B8 | Analyzer/agent unit tests against baseline classifier and proposer | unit | 1 | step-text leakage: 2 failures; fix proposer: 1 failure |
| B9 | `python -m unittest discover -s tests` against baseline `agent/` | unit (Python) | 1 | 8 failures, 2 errors (guard bypasses, no config support) |
| B10 | `./mvnw -q exec:java -Dexec.mainClass=com.analysis.failure.FailureAnalysisAgent` on a real failing run | analyzer | 0 | proposed weakening the test (finding F7) |
| A1 | `./mvnw -B test -Dtestng.suite.file=testng.xml -DbaseURI=http://localhost:3300` (server `PORT=3300`) | E2E, live broker | 0 | 33 run, 33 passed (235 steps) |
| A2 | `./mvnw -B test -Dtestng.suite.file=testng-unit.xml` | unit, offline | 0 | 31 run, 31 passed |
| A3 | `./mvnw -B test -Dtestng.suite.file=testng-kafka-it.xml` | Kafka IT, live broker | 0 | 3 run, 3 passed |
| A4 | `cd agent && python -m unittest discover -s tests -v` | unit (Python) | 0 | 8 run, 8 passed |
| A5 | A1 against the same 3 mutants | E2E vs mutant | 1, 1, 1 | **all 3 killed** for the named reason |
| A6 | B10 on the same failing run after the fix | analyzer | 0 | producer-first proposal, no test edit |

Evidence: [`artifacts/baseline/`](artifacts/baseline/) and [`artifacts/after/`](artifacts/after/).

## 2. Inventory

Counts are from Surefire/TestNG XML and `target/cucumber.json`. Declarations are labelled as such.

| Suite / lane | Declared | Executed | Passed | Failed | Skipped | Blocked / not run |
|---|---|---|---|---|---|---|
| Cucumber + TestNG main suite (`testng.xml`), baseline | 7 features; 26 `Scenario` + 1 `Scenario Outline` x 4 rows = 30 | 30 | 30 | 0 | 0 | 0 |
| Same suite after Task 1 | 29 `Scenario` + 1 outline x 4 = 33 | 33 | 33 | 0 | 0 | 0 |
| Rerun suite (`testng-rerun.xml`) | reads `target/rerun.txt` | 0 when the previous run is green | n/a | 0 | 0 | 0 |
| Java unit tests | baseline: none | 0 -> 31 | 31 | 0 | 0 | 0 |
| Kafka utility integration (`testng-kafka-it.xml`) | baseline: none | 0 -> 3 | 3 | 0 | 0 | 0 |
| Python agent tests | baseline: none | 0 -> 8 | 8 | 0 | 0 | 0 |
| Full Docker stack (`docker compose up --build ...`) | 1 command | not run | | | | Not run in this session: it runs the same Cucumber suite as the hybrid lane above, and its port binding (9092, 3001) conflicts with the broker already used for the audit |
| Setup assistant (`agent/main.py`, OpenAI Responses API) | interactive | not run | | | | Live model lane: not run, awaiting the repository owner's approval for model spend |
| Failure-analysis LLM summary | optional | not run | | | | Live model lane: now needs `-Dfailure.llm.enabled=true`; not run, awaiting approval for model spend |

No disabled tests, retries, `@Ignore`/`enabled=false`, empty feature files, pending/undefined steps or
assertion-free scenarios were found. Every scenario's last steps assert HTTP status and/or Kafka content.

## 3. Integrity findings

Each suspected hole was exercised, not only read. "Mutant" means a temporary server copy with one
behavioural fault (`scripts/quality/mutation_probe.py`; the repo's `server/` is never modified).

| ID | Finding | How it was shown | Repair | Regression proof |
|---|---|---|---|---|
| F1 | **Stale events could satisfy or break assertions.** Both scenario consumers sought to offset 0, so an event left in the topic by an earlier run with the same key satisfied `waitFor...` (false pass, e.g. a `*_DELETED` event that the current run never published) or tripped `assertNo...` (false failure). | `ConsumerFreshnessIT` against the baseline logic: 3/3 failed (`Expected AssertionError ... nothing was thrown`, `Unexpected Kafka event found`). [evidence](artifacts/baseline/consumer-freshness-it-before-fix.txt) | Consumers now `seekToEnd` and resolve `position()` before the API action runs (start offsets are attached to the report). `-DkafkaConsumerStartPosition=beginning` restores the old behaviour. | IT 3/3 green; full suite 33/33 green with the new positioning. |
| F2 | **Timestamp was presence-only** (`assertNotNull`). Any string, including the epoch, passed. | Mutant `bad-event-timestamp` (every event dated 1970-01-01): baseline suite 30/30 green. | `KafkaTimestampAssertions`: ISO-8601 UTC instant, not in the future (30 s skew), not older than `kafkaEventMaxAgeMs` (default 5 min). | Mutant killed: 17 Kafka scenarios fail with `Kafka timestamp 1970-01-01T00:00:00Z is older than the freshness window of 300000 ms`. Unit tests for epoch, non-ISO, future and null. |
| F3 | **"validate data removal" only checked DELETE returned 200.** | Mutant `delete-keeps-entity` (200 + `*_DELETED` event, entity kept): baseline 30/30 green. | The step now GETs the entity and requires 404. | Mutant killed: `client/account/transaction should not be retrievable after DELETE (GET after delete) expected [404] but found [200]`. |
| F4 | **3 of 16 documented event types were never asserted**: `ACCOUNT_PATCHED`, `PORTFOLIO_UPDATED`, `TRANSACTION_PATCHED`. | Mutant `skip-patch-put-events` (200, no event): baseline 30/30 green. | 3 scenarios added (`@KafkaPatchAccount`, `@KafkaUpdatePortfolio`, `@KafkaPatchTransaction`). | Mutant killed: 3 scenarios fail with `Timed out after 10000 ms waiting for Kafka event ... eventType='ACCOUNT_PATCHED'` (and the other two). |
| F5 | **Implicit live LLM call.** `FailureAnalysisExecutionListener` runs after every suite; when any scenario failed and `OPENAI_API_KEY` was present, failure context was sent to OpenAI automatically. Records also print every field, so a logged config would print the key. | Read `OpenAiCompatibleConfig.isEnabled()` (key + model only); key happens to be set on this machine. | Live calls need `-Dfailure.llm.enabled=true` / `FAILURE_LLM_ENABLED=true`; without it the key is not even resolved. `toString()` redacts the key. The knowledge base for the prompt is built lazily. | `FailureAgentSupportTest.llmSummaryNeedsAnExplicitOptInEvenWhenAKeyIsConfigured`, `disabledSummaryGeneratorMakesNoCallAndReturnsNull`. |
| F6 | **Analyzer diagnosis inverted by step wording.** Negative steps quote the backend message they expect ("... contain `Client not found for clientId=`"). When the backend *accepted* the invalid request (HTTP 201 instead of 400) the classifier matched the quoted text and reported "the backend rejected the request". | Unit test on the baseline classifier: 2 failures (`expected [API_ASSERTION_FAILURE] but found [RELATIONSHIP_VALIDATION_FAILURE]`). [evidence](artifacts/baseline/analyzer-step-text-leakage-before-fix.txt) | Classify on the error message first; scenario/step wording is only a fallback when the error is not decisive. | `FailureAnalyzerTest.expectationWordingInTheStepDoesNotOverrideTheActualError` and the fallback test. |
| F7 | **Fix proposer could weaken a test until it passes on a regression.** For a missing `ACCOUNT_PATCHED` it proposed editing the feature to expect `ACCOUNT_CREATED`, an event type taken from *other* entities' records (parallel scenarios). An unused expected-key regex shows key matching was intended. A substring check also treated `X_V2` as `X`. | Real run: `FailureAnalysisAgent` on the `skip-patch-put-events` mutant output proposed `"ACCOUNT_PATCHED" -> "ACCOUNT_CREATED"`. [evidence](artifacts/baseline/fix-proposer-weakening-before-fix.txt) | Candidates only come from inspected records with the same key; exact event-type matching; otherwise a producer-first proposal with no file edit. | `FailureAgentSupportTest.fixProposerNeverWeakensTheTestFromAnotherEntitysEvent`; the same real run now prints the producer-first proposal ([after](artifacts/after/failure-agent-on-mutant-after-fix.txt)). |
| F8 | **Line coverage that proved nothing.** At baseline 118 lines of `com.analysis.ai.rag` were "covered" on every run because the LLM summary generator loaded the knowledge base eagerly, with no assertion on retrieval. | JaCoCo baseline: `com.analysis.ai.rag` 69.0% lines in the E2E lane with zero tests targeting it. | Lazy loading (F5) and `RetrievalServiceTest` (ranking, stop words, limit, determinism, node_modules/target exclusion). | E2E-lane main coverage *drops* from 25.3% to 14.9% (honest), unit lane now asserts `rag` at 94.7% lines. |
| F9 | **Rerun command pointed at the wrong server.** `RerunCommandBuilder` read only `config.properties`, ignoring `-DbaseURI` used by the run. | Unit test with `-DbaseURI=http://localhost:3300`. | Same resolution order as the test layer: JVM property, env, config. | `rerunCommandPrefersScenarioTagsAndHonoursTheRuntimeBaseUri`. |
| F10 | **Setup-agent shell guard bypasses.** The denylist blocked `docker compose down -v` but not the README's own `docker compose -f docker-compose.kafka.yml down -v`; Windows/PowerShell deletion (`del`, `rd`, `Remove-Item`), `taskkill` and `curl ... \| sh` also passed. | Python tests against the baseline `agent/`: 7 guard cases failed. [evidence](artifacts/baseline/agent-guard-tests-against-baseline.txt) | Patterns added (compose `down` with `-v/--volumes` anywhere, Windows destructive commands, piping into an interpreter). It is still a denylist behind a user confirmation, not a sandbox. | `ShellGuardTest` (11 blocked, 5 documented commands still allowed). |
| F11 | **Hard-coded port 3000** in `server/index.js` and in the setup agent's suggested commands. | Read; baseline server needed a shim to avoid 3000. | `PORT` env (default 3000) for the server; `AI_KAFKA_VALIDATOR_BASE_URI` / `BASE_URI` for the agent (default `http://localhost:3000`). | A1 ran on the repo server with `PORT=3300`; `FrameworkKnowledgeTest`. |
| F12 | `mvnw` was committed without the executable bit, so `./mvnw` fails on Linux CI. | `git ls-files -s mvnw` showed `100644`. | Mode set to `100755`. | CI uses `./mvnw`. |

Documented, not changed:

- **Tautological event-type parameter.** "the consumed Kafka event metadata should match ..." and the delete steps pass
  the consumed event's own `eventType` as the expected value. The consumer already selected the record by expected
  key **and** event type, so the type is still verified; the metadata step itself does not add that check.
- **Negative assertions are time-bounded absence** ("no event within 3000 ms"). The server awaits the producer
  acknowledgement before answering HTTP, so an event for a rejected request would already be in the log when the
  4xx arrives; the window is conservative rather than a proof of absence.
- **Surefire collapses same-named Scenario Outline rows on failure.** Against the delete mutant Surefire reported
  32 run / 3 failed while `cucumber.json` had 33 scenarios / 4 failed (the four `ClientService` rows share a name).
  Scenario counts in this audit come from `cucumber.json`.
- Entity ids are short random numbers (`A` + 6 digits; seed data contains `A123456`), so a create can collide with
  probability around 1e-6 per account. Not observed; not changed.

## 4. Coverage matrix

Legend: **covered** means an assertion that fails when the behaviour breaks (shown by a mutant or a unit test
where marked). "Gap (open)" items are recorded for a later iteration.

### 4.1 API to Kafka event contract (16 event types)

| Rule | Expected assertions | Baseline tests | Gap | Repair / proof |
|---|---|---|---|---|
| `CLIENT_CREATED/UPDATED/PATCHED/DELETED` | topic, key, type, entity type, clientId, timestamp, payload = HTTP body, delete payload empty | `ClientKafkaE2E` 4 scenarios | timestamp presence-only (F2), stale match (F1) | fixed F1, F2 |
| `ACCOUNT_CREATED/UPDATED/DELETED` | as above (`payload.similar(response)`) | `AccountKafkaE2E` 3 | F1, F2 | fixed |
| `ACCOUNT_PATCHED` | as above | **none** | F4 | `@KafkaPatchAccount`; mutant killed |
| `PORTFOLIO_CREATED/PATCHED/DELETED` | as above | `PortfolioKafkaE2E` 3 | F1, F2 | fixed |
| `PORTFOLIO_UPDATED` | as above | **none** | F4 | `@KafkaUpdatePortfolio`; mutant killed |
| `TRANSACTION_CREATED/UPDATED/DELETED` | as above | `TransactionKafkaE2E` 3 | F1, F2 | fixed |
| `TRANSACTION_PATCHED` | as above | **none** | F4 | `@KafkaPatchTransaction`; mutant killed |
| Event-type coverage | | **13 / 16** | | **16 / 16** |
| Envelope schema, event ids, ordering per key, duplicates, trace context | versioned contract | none (no schema; payload compared to HTTP only) | not a Task 1 repair | Task 2 feature |

### 4.2 Business rules in the mock backend

| Rule (server/index.js) | Expected assertions | Existing tests | Gap |
|---|---|---|---|
| Account.clientId must exist (POST, PUT) | 400 + message + no event | `@NegativeAccount` x2 | PATCH path not covered (open) |
| Portfolio.clientId must exist (POST, PATCH) | 400 + message + no event | `@NegativePortfolio` x2 | PUT path not covered (open) |
| Transaction.clientId / accountId exist, owner match (POST, PUT) | 400 + message + no event | `@NegativeTransaction` x4 | PATCH path not covered (open) |
| Delete blocked: client with transactions / accounts / portfolios; account with transactions | 409 + message + no `*_DELETED` | `@NegativeDelete` x4 | covered |
| Delete allowed: portfolio, transaction | 200 + event | Kafka delete scenarios | covered |
| Entity removed after DELETE | GET 404 | **none** (F3) | fixed, mutant killed |
| 404 for PUT/PATCH/DELETE of unknown id; 409 duplicate create; 400 missing id; 403 without token | status + no event | none | Gap (open): server rules not exercised by any scenario |
| Cross-entity chain client -> account -> transaction | ids link, events on 3 topics | `@CrossEntityE2E` 1 | covered for creates; Task 2 adds a versioned chain contract |

### 4.3 Failure Analysis Agent and setup agent

| Component | Expected assertions | Baseline | After |
|---|---|---|---|
| Classifier (9 categories) | category per real error message; precedence | none | `FailureAnalyzerTest` (7 data rows + leakage + fallback) |
| Fix proposer | rename vs key mismatch vs nothing published vs producer defect | none | 3 tests incl. F7 |
| Rerun command | scenario tags, runtime base URI | none | 1 test (F9) |
| Cucumber parser | first failed step, error, rerun reference, tags | none | 2 tests |
| LLM gate | no call without opt-in, key redacted | none | 2 tests (F5) |
| Keyword retrieval (`RetrievalService`, `ProjectKnowledgeBase`) | ranking, stop words, limit, exclusions | none (lines executed without assertions, F8) | 4 tests |
| Markdown/HTML formatters | content of `failure-analysis.md/html` | none | Gap (open): exercised only by failing runs, no assertion on content |
| Setup agent guard / knowledge / retrieval / memory (Python) | blocked commands, configured URI, ranking | none | 8 tests (F10, F11) |
| Setup agent dialogue loop (`main.py`, OpenAI) | n/a offline | none | not run (live model) |

## 5. Line and branch coverage

Tools: **JaCoCo 0.8.12** for Java, **coverage.py 7.18.0** for the Python agent. Lanes keep separate denominators.
`test-scope` is the framework code under `src/test` (API clients, Kafka consumers/validators, step definitions,
POJOs, utils), measured with the JaCoCo CLI over `target/test-classes`, excluding the unit-test classes themselves
(`(Test|IT)$`, `com.kafka.it`, `com.analysis` test classes) so baseline and after compare the same classes.

| Lane | Scope (denominator) | Baseline 65ba12c | After Task 1 |
|---|---|---|---|
| E2E, live broker | `src/main` (failure analysis), lines / branches | 294 / 1163 = **25.3%**, 106 / 602 = **17.6%** | 180 / 1205 = **14.9%**, 44 / 634 = **6.9%** |
| E2E, live broker | `src/test` framework classes | 1207 / 1288 = **93.7%**, 88 / 122 = **72.1%** | 1231 / 1322 = **93.1%**, 84 / 134 = **62.7%** |
| Unit, offline | `src/main` | no unit tests (0%) | 720 / 1205 = **59.8%**, 344 / 634 = **54.3%** |
| Python agent unit, offline | `agent/` (statements + branches) | no tests (0%) | **41%** (`main.py` 0%: needs the OpenAI client and an interactive key) |

How to read this: the E2E drop in `src/main` is the removal of assertion-free line coverage (F8), not lost tests.
Framework branch coverage in the E2E lane drops because the repairs added branches (start position, timestamp
bounds) that the E2E lane does not take; the unit lane asserts them. High line coverage of `src/test` at baseline
coexisted with three surviving mutants, which is why the mutants, not the percentage, are the regression proof.
Node server line coverage is **unmeasured** (no c8/istanbul instrumentation; named route/rule coverage is in 4.2).

Artifacts: `artifacts/baseline/e2e-summary.json`, `artifacts/baseline/jacoco-*.csv`,
`artifacts/after/task1-*-summary.json`, `artifacts/after/task1-*-jacoco-*.csv`,
`artifacts/after/agent-coverage-after-task1.txt`.

After Task 2 (same tools and exclusions; the denominators grow because Task 2 added `com.contract` and
`com.analysis.eval` to `src/main` and the `@EventContract` step code to `src/test`, so these numbers are not
comparable to the columns above):

| Lane | Scope (denominator) | After Task 2 (final run, after the independent review fixes) |
|---|---|---|
| Unit, offline (86 tests) | `src/main`, lines / branches | 1566 / 2104 = **74.4%**, 812 / 1214 = **66.9%** (`com.contract` 93.2% / 77.5%, `com.analysis.eval` 94.2% / 89.2%) |
| E2E, live broker (34 scenarios, 239 steps) | `src/main` | 572 / 2104 = **27.2%**, 232 / 1214 = **19.1%** (`com.contract` 62.2% / 40.6%: only the clean path runs live) |
| E2E, live broker | `src/test` framework classes | 1469 / 1581 = **92.9%**, 117 / 184 = **63.6%** |
| Kafka utility IT | consumer freshness | 3 / 3 passed (not a coverage lane) |
| Python agent unit, offline | `agent/` | **41%** (unchanged; 8 / 8 tests) |

Artifacts: `artifacts/after/task2-unit-summary.json`, `artifacts/after/task2-e2e-summary.json`,
`artifacts/after/task2-kafka-it-summary.json`.

The three mutants were re-run against the final suite (34 scenarios): all three are still killed (4, 18 and 4
failures). The `@EventContract` scenario now fails on two of them by itself: `bad-event-timestamp` with
`EVENT CONTRACT FAILED: HTTP_EVENT_MISMATCH ... pointer=/timestamp` (event stamped outside its SERVER span), and
`skip-patch-put-events` with `EVENT CONTRACT FAILED: MISSING_EVENT on event=transaction-events#<key>:TRANSACTION_PATCHED`
([evidence](artifacts/after/mutation-probe-after-task2.txt)).

## 6. Before vs after

| Measure | Baseline | After Task 1 |
|---|---|---|
| E2E scenarios (cucumber.json) | 30 passed / 30 | 33 passed / 33 |
| E2E steps | 211 passed | 235 passed |
| Java unit tests | 0 | 31 passed |
| Kafka IT | 0 | 3 passed |
| Python agent tests | 0 | 8 passed |
| Event types asserted | 13 / 16 | 16 / 16 |
| Mutants killed by the suite | 0 / 3 | 3 / 3 |
| Live model calls possible without opt-in | yes (any failing run with a key in env) | no |

## 7. Blocked or not-run lanes

| Lane | Status | Exact requirement |
|---|---|---|
| Remote CI | not run | Push `feature/event-contract-replay` to GitHub; the workflow then runs `offline` and `kafka-e2e`. |
| Full Docker stack | not run in this session | Free host ports 9092 and 3001, then `docker compose up --build --abort-on-container-exit --exit-code-from api-tests`. |
| Live LLM summary / setup assistant | not run, awaiting the repository owner's approval for model spend | `-Dfailure.llm.enabled=true` plus a provider key and model; the setup assistant needs `OPENAI_API_KEY` and `pip install -r agent/requirements.txt`. |
| Node server line coverage | unmeasured | Add c8 and a graceful-shutdown path that flushes V8 coverage on Windows. |
