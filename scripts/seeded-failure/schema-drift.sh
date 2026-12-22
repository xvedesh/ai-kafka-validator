#!/usr/bin/env bash
# Seeded-failure detector for event contract v1 (separate from the normal suite, which never sets the fault).
#
#   scripts/seeded-failure/schema-drift.sh            offline replay only (no broker, no server)
#   scripts/seeded-failure/schema-drift.sh --live     also: seeded server + real broker + offline replay of that capture
#
# The fault: the mock API started with --seeded-fault=transaction-amount-as-string answers HTTP 201/200 with an
# integer amount but publishes TRANSACTION_* events whose payload.amount is a string.
# Each lane runs a command that FAILS; this script exits 0 only if every lane failed for the named reason
# (SCHEMA_VIOLATION at /payload/amount), and 1 if a lane passed or failed for any other reason.
set -uo pipefail

cd "$(dirname "$0")/../.."
PORT="${PORT:-3300}"
BOOTSTRAP="${KAFKA_BOOTSTRAP_SERVERS:-localhost:9092}"
# One pattern, matched on the single "EVENT CONTRACT FAILED" line: reason, event, pointer, expected and actual together.
NAMED='SCHEMA_VIOLATION on event=transaction-events/[0-9]+@[0-9]+ eventId=[0-9a-f-]+ pointer=/payload/amount expected=integer actual=string'
OUT=target/seeded-failure
mkdir -p "$OUT"
status=0

expect_named_failure() { # <label> <log> <exit code>
  local label="$1" log="$2" code="$3"
  if [ "$code" -eq 0 ]; then
    echo "[seeded] $label: PASSED - the seeded fault was NOT detected"; status=1; return
  fi
  if grep -Eq "EVENT CONTRACT FAILED: $NAMED" "$log"; then
    echo "[seeded] $label: failed as expected -> $(grep -m1 -Eo "$NAMED" "$log")"
  else
    echo "[seeded] $label: failed for a different reason (see $log)"; status=1
  fi
}

replay() { # <capture> <log>
  env -u OPENAI_API_KEY ./mvnw -B -q compile exec:java -Dexec.mainClass=com.contract.ReplayGate -Dexec.args="$1" > "$2" 2>&1
}

replay src/test/resources/contract-replay/v1/schema-drift.json "$OUT/offline-replay-fixture.txt"
expect_named_failure "offline replay of contract-replay/v1/schema-drift.json" "$OUT/offline-replay-fixture.txt" $?

if [ "${1:-}" = "--live" ]; then
  ( cd server && npm run reset-data > /dev/null && PORT="$PORT" KAFKA_BOOTSTRAP_SERVERS="$BOOTSTRAP" \
      exec node index.js --seeded-fault=transaction-amount-as-string ) > "$OUT/seeded-server.txt" 2>&1 &
  server_pid=$!
  trap 'kill "$server_pid" 2>/dev/null' EXIT
  ready=0
  for _ in $(seq 1 120); do
    if curl -sf "http://localhost:$PORT/health" | grep -Eq '"seededFault": *"transaction-amount-as-string"'; then ready=1; break; fi
    sleep 0.5
  done
  if [ "$ready" -ne 1 ]; then
    echo "[seeded] live lane BLOCKED: seeded server did not report seededFault on port $PORT (needs Kafka on $BOOTSTRAP)"
    tail -5 "$OUT/seeded-server.txt"; exit 1
  fi
  started=$(date +%s)
  env -u OPENAI_API_KEY ./mvnw -B test -Dtestng.suite.file=testng.xml -Dcucumber.filter.tags=@EventContract \
      -DbaseURI="http://localhost:$PORT" -DkafkaBootstrapServers="$BOOTSTRAP" -Djacoco.skip=true > "$OUT/live-seeded-run.txt" 2>&1
  expect_named_failure "live @EventContract against the seeded server (real broker)" "$OUT/live-seeded-run.txt" $?
  kill "$server_pid" 2>/dev/null; trap - EXIT

  capture=$(ls -t target/event-contract/live/chain-*.json 2>/dev/null | grep -v -- '-report.json$' | head -1)
  if [ -n "$capture" ] && [ "$(stat -c %Y "$capture")" -ge "$started" ]; then
    replay "$capture" "$OUT/offline-replay-live-capture.txt"
    expect_named_failure "offline replay of the live seeded capture $capture" "$OUT/offline-replay-live-capture.txt" $?
  else
    echo "[seeded] no live capture was written by this run"; status=1
  fi
fi

if [ "$status" -eq 0 ]; then
  echo "[seeded] SEEDED FAULT DETECTED for the named reason SCHEMA_VIOLATION /payload/amount in every lane"
fi
exit "$status"
