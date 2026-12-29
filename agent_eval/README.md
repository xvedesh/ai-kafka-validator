# agent_eval

Runs an agent (a scripted policy or a real model) on back-office tasks against the mock API and records, per run,
what the agent claimed, its tool calls and every Kafka record published while it worked. The grader is the Java
`com.agenteval.AgentRunGate`; this package only records.

Full description, verdicts and limits: [../docs/agent-action-eval.md](../docs/agent-action-eval.md).

```bash
python -m unittest discover -s tests -t . -v            # offline tests, standard library only
pip install -r requirements.txt                         # kafka-python, to record runs against a broker
python -m agent_eval.run --plan tasks/v1/planted.json   # the 37 planted scripted runs (no model)
python -m agent_eval.show <run file>                    # print a recorded run: task, tool calls by step, claim, Kafka events
```

A skill (`skills/<name>.md`) is extra instructions appended to the unchanged base prompt with `--skill <name>`;
the run file records its name and hash, and the run id gets `+<name>`.

A model run is opt-in and capped (`AGENT_EVAL_LIVE=true`, `--max-calls`, `--max-input-tokens`,
`--max-output-tokens`, and `pip install -r requirements-live.txt`). CI never starts one.
