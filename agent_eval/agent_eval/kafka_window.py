"""Everything published to the eval topics while one agent run was in progress, read from the broker itself.

The window is [end offsets before the run, end offsets after the run). The eval environment runs one agent at a
time against its own broker, so every record in the window was caused by that run. The grader works from these
records, not from the agent's words and not from the tool layer's own log.
"""
from __future__ import annotations

import json
import secrets
import time
from typing import Any

from .api import SCHEMA_URL, SERVICE_NAME

CONSUMER_GROUP = "agent-eval-capture"


class KafkaWindow:
    def __init__(self, bootstrap_servers: str, topics: list[str], timeout_s: float = 30.0):
        from kafka import KafkaConsumer, TopicPartition  # lazy: only live runs need the client

        self.timeout_s = timeout_s
        self.consumer = KafkaConsumer(bootstrap_servers=bootstrap_servers, group_id=None, enable_auto_commit=False,
                                      client_id=f"{CONSUMER_GROUP}-{secrets.token_hex(4)}")
        self.partitions = []
        deadline = time.time() + timeout_s
        for topic in topics:
            found = None
            while time.time() < deadline:
                found = self.consumer.partitions_for_topic(topic) if topic in self.consumer.topics() else None
                if found:
                    break
                time.sleep(0.5)
            if not found:
                self.consumer.close()
                raise RuntimeError(f"Kafka topic '{topic}' has no partitions at {bootstrap_servers} "
                                   f"(is the broker up?)")
            self.partitions.extend(TopicPartition(topic, partition) for partition in sorted(found))
        self.consumer.assign(self.partitions)

    def end_offsets(self) -> dict[str, int]:
        ends = self.consumer.end_offsets(self.partitions)
        return {f"{tp.topic}-{tp.partition}": int(offset) for tp, offset in ends.items()}

    def read(self, start: dict[str, int], end: dict[str, int]) -> list[dict[str, Any]]:
        """Records with start <= offset < end, per partition, in (topic, partition, offset) order."""
        wanted = {}
        for tp in self.partitions:
            name = f"{tp.topic}-{tp.partition}"
            if end.get(name, 0) > start.get(name, 0):
                wanted[tp] = (start[name], end[name])
                self.consumer.seek(tp, start[name])
        records: list[dict[str, Any]] = []
        done: set[Any] = set()
        deadline = time.time() + self.timeout_s
        while len(done) < len(wanted) and time.time() < deadline:
            batch = self.consumer.poll(timeout_ms=500)
            for tp, messages in batch.items():
                if tp not in wanted:
                    continue
                first, last = wanted[tp]
                for message in messages:
                    if first <= message.offset < last:
                        records.append(_to_record(message))
                    if message.offset >= last - 1:
                        done.add(tp)
        if len(done) < len(wanted):
            raise RuntimeError(f"Kafka window read timed out: {len(done)}/{len(wanted)} partitions complete")
        records.sort(key=lambda record: (record["topic"], record["partition"], record["offset"]))
        return records

    def close(self) -> None:
        self.consumer.close()


def _to_record(message: Any) -> dict[str, Any]:
    headers = {key: (value.decode("utf-8") if value is not None else None) for key, value in (message.headers or [])}
    raw = message.value.decode("utf-8") if message.value is not None else None
    try:
        value = json.loads(raw) if raw is not None else None
    except ValueError:
        value = raw
    key = message.key.decode("utf-8") if message.key is not None else None
    return {"topic": message.topic, "partition": message.partition, "offset": message.offset, "key": key,
            "headers": headers, "value": value}


def consumer_spans(records: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """One CONSUMER span per record, continuing the PRODUCER span named by the record's traceparent header.

    Same meaning as in the Java capture: this consumer derived the span from a header it has just read, so it shows
    the header was readable at consume time. It is not evidence that an independent service continued the trace.
    """
    spans = []
    for record in records:
        parts = str((record.get("headers") or {}).get("traceparent") or "").split("-")
        if len(parts) != 4 or len(parts[1]) != 32 or len(parts[2]) != 16:
            continue
        now = str(time.time_ns())
        attributes = {
            "messaging.system": "kafka",
            "messaging.operation.type": "process",
            "messaging.operation.name": "process",
            "messaging.destination.name": record["topic"],
            "messaging.destination.partition.id": str(record["partition"]),
            "messaging.kafka.offset": record["offset"],
            "messaging.kafka.message.key": record["key"],
            "messaging.consumer.group.name": CONSUMER_GROUP,
        }
        value = record.get("value")
        if isinstance(value, dict) and value.get("eventId"):
            attributes["messaging.message.id"] = value["eventId"]
        spans.append({"traceId": parts[1], "spanId": secrets.token_hex(8), "parentSpanId": parts[2],
                      "name": "process " + record["topic"], "kind": "CONSUMER", "startTimeUnixNano": now,
                      "endTimeUnixNano": now, "attributes": attributes,
                      "resource": {"service.name": SERVICE_NAME}, "schemaUrl": SCHEMA_URL})
    return spans
