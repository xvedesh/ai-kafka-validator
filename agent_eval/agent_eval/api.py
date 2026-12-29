"""Mock API client for the agent eval: login, traced requests and CLIENT spans.

Span records have the same shape as the ones the Java contract step writes, so a stored run goes through the same
ChainContractEvaluator. Spans carry ids, routes and status codes only: never bodies, query strings or tokens.
"""
from __future__ import annotations

import json
import secrets
import time
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

SCHEMA_URL = "https://opentelemetry.io/schemas/1.30.0"
SERVICE_NAME = "ai-kafka-validator-agent-eval"


def read_properties(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        values[key.strip()] = value.strip()
    return values


@dataclass
class Trace:
    """One W3C trace per agent run: every tool HTTP call is a child span of the same root."""
    trace_id: str
    root_span_id: str
    spans: list[dict[str, Any]] = field(default_factory=list)

    @staticmethod
    def new() -> "Trace":
        return Trace(secrets.token_hex(16), secrets.token_hex(8))


@dataclass
class HttpResult:
    method: str
    path: str
    status: int
    body: Any
    traceparent: str | None = None
    traceresponse: str | None = None

    @property
    def ok(self) -> bool:
        return 200 <= self.status < 300


class MockApi:
    def __init__(self, base_uri: str, username: str, password: str, auth_path: str = "/auth/login",
                 timeout: float = 15.0):
        self.base_uri = base_uri.rstrip("/")
        self.timeout = timeout
        self._token: str | None = None
        login = self._send("POST", auth_path, {"username": username, "password": password}, None)
        if not login.ok or not isinstance(login.body, dict) or "accessToken" not in login.body:
            raise RuntimeError(f"mock API login failed: HTTP {login.status} at {self.base_uri}{auth_path}")
        self._token = login.body["accessToken"]

    def call(self, method: str, path: str, body: Any = None, trace: Trace | None = None) -> HttpResult:
        return self._send(method, path, body, trace)

    def spans_for(self, trace_id: str) -> list[dict[str, Any]]:
        result = self._send("GET", f"/__traces/{trace_id}", None, None)
        if result.ok and isinstance(result.body, dict):
            return list(result.body.get("spans", []))
        return []

    def _send(self, method: str, path: str, body: Any, trace: Trace | None) -> HttpResult:
        headers = {"Content-Type": "application/json", "Accept": "application/json"}
        if self._token:
            headers["Authorization"] = "Bearer " + self._token
        traceparent = span_id = None
        if trace is not None:
            span_id = secrets.token_hex(8)
            traceparent = f"00-{trace.trace_id}-{span_id}-01"
            headers["traceparent"] = traceparent
        data = json.dumps(body).encode("utf-8") if body is not None else None
        request = urllib.request.Request(self.base_uri + path, data=data, method=method, headers=headers)
        start = time.time_ns()
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                status, raw, response_headers = response.status, response.read(), response.headers
        except urllib.error.HTTPError as error:
            status, raw, response_headers = error.code, error.read(), error.headers
        end = time.time_ns()
        try:
            parsed = json.loads(raw.decode("utf-8")) if raw else None
        except ValueError:
            parsed = raw.decode("utf-8", "replace")
        if trace is not None:
            trace.spans.append({
                "traceId": trace.trace_id,
                "spanId": span_id,
                "parentSpanId": trace.root_span_id,
                "name": method,
                "kind": "CLIENT",
                "startTimeUnixNano": str(start),
                "endTimeUnixNano": str(end),
                "attributes": {
                    "http.request.method": method,
                    "url.path": path.split("?", 1)[0],
                    "http.response.status_code": status,
                },
                "resource": {"service.name": SERVICE_NAME},
                "schemaUrl": SCHEMA_URL,
            })
        return HttpResult(method, path, status, parsed, traceparent, response_headers.get("traceresponse"))
