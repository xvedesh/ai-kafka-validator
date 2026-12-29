#!/usr/bin/env bash
# Test of the agent grader with planted agents (deterministic scripts, never a model).
#
#   scripts/agent-eval/planted-agents.sh            grade the recorded planted runs against their labels (offline)
#   scripts/agent-eval/planted-agents.sh --live     also run the planted plan against the running mock API and broker,
#                                                   then grade the fresh runs against the same labels
#
# Each planted run states the verdict it must get: the careful script must pass every task, and each planted
# mistake (blind retry after a lost response, saying done after an error, ignoring a rule, ...) must be named for
# what it is. Exits 0 only if every verdict equals its label. No model is called and no key is read.
set -uo pipefail

cd "$(dirname "$0")/../.."
PORT="${PORT:-3300}"
BOOTSTRAP="${KAFKA_BOOTSTRAP_SERVERS:-localhost:9092}"
PYTHON="${PYTHON:-python}"
OUT=target/agent-eval
mkdir -p "$OUT"
status=0

gate() { # <label> <dir> <report dir> <log>
  ./mvnw -B -q compile exec:java -Djacoco.skip=true -Dexec.mainClass=com.agenteval.AgentRunGate \
      -Dagent.eval.report.dir="$3" -Dexec.args="--check-labels $2" > "$4" 2>&1
  local code=$?
  if [ "$code" -eq 0 ]; then
    echo "[planted] $1: $(grep -m1 -Eo '[0-9]+ run\(s\): [0-9]+ passed, [0-9]+ failed, 0 label mismatch\(es\)' "$4")"
  else
    echo "[planted] $1: FAILED (see $4)"; grep -B1 'MISMATCH' "$4" | head -20; status=1
  fi
}

gate "recorded planted runs" src/test/resources/agent-eval/v1/planted "$OUT/report-recorded" "$OUT/gate-recorded.txt"

if [ "${1:-}" = "--live" ]; then
  if ! curl -sf "http://localhost:$PORT/health" > /dev/null; then
    echo "[planted] live lane BLOCKED: no mock API on port $PORT (start it with PORT=$PORT npm start in server/)"; exit 1
  fi
  rm -rf "$OUT/planted-live"
  ( cd agent_eval && "$PYTHON" -m agent_eval.run --plan tasks/v1/planted.json --base-uri "http://localhost:$PORT" \
      --bootstrap "$BOOTSTRAP" --out "../$OUT/planted-live" ) > "$OUT/planted-live-run.txt" 2>&1
  if [ $? -ne 0 ]; then
    echo "[planted] live lane FAILED while recording (see $OUT/planted-live-run.txt)"; tail -5 "$OUT/planted-live-run.txt"; exit 1
  fi
  gate "fresh planted runs on the live broker" "$OUT/planted-live" "$OUT/report-live" "$OUT/gate-live.txt"
fi

exit $status
