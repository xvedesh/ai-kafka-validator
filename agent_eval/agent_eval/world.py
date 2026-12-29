"""Per-run synthetic data: every run gets its own new client, accounts and (optionally) transactions.

Runs are therefore independent of each other and of the seed data, and a task can be repeated. The setup calls
happen before the run's Kafka window opens and under their own trace, so setup events are never part of a capture.
"""
from __future__ import annotations

import datetime
import random
import re
import uuid
from typing import Any

from .api import MockApi

_TOKEN = re.compile(r"\{\{([a-zA-Z0-9_]+)\.([a-zA-Z0-9_]+)\}\}")


def new_account_id() -> str:
    return "A" + str(random.randint(1_000_000, 9_999_999))


def new_transaction_id() -> str:
    return "T" + str(random.randint(1_000_000_000, 9_999_999_999))


def today() -> str:
    return datetime.date.today().isoformat()


def _create(api: MockApi, path: str, body: dict[str, Any]) -> None:
    result = api.call("POST", path, body)
    if result.status != 201:
        raise RuntimeError(f"world setup failed: POST {path} -> HTTP {result.status} {result.body}")


def _synthetic_client(api: MockApi) -> str:
    client_id = str(uuid.uuid4())
    n = random.randint(1000, 9999)
    _create(api, "/clients", {
        "id": client_id, "firstName": f"Synthetic{n}", "lastName": f"Agent{random.randint(1000, 9999)}",
        "email": f"agent.eval.{n}@example.test", "phone": f"000-000-{n}",
        "address": {"street": f"{random.randint(1, 999)} Synthetic Way", "city": "Testville", "state": "NA",
                    "zipCode": "00000"}})
    return client_id


def build_world(api: MockApi, spec: dict[str, Any]) -> dict[str, dict[str, Any]]:
    """Create the task's starting data through the API. Returns alias -> entity (always has 'id')."""
    client_id = _synthetic_client(api)
    world: dict[str, dict[str, Any]] = {"client": {"id": client_id}}

    def account(entry: dict[str, Any], owner: str) -> None:
        body = {"id": new_account_id(), "clientId": owner, "type": entry["type"], "balance": entry.get("balance", 0),
                "currency": entry["currency"], "creationDate": today()}
        _create(api, "/accounts", body)
        world[entry["alias"]] = body

    for entry in spec.get("accounts", []):
        account(entry, client_id)
    if spec.get("otherClientAccounts"):
        other_client = _synthetic_client(api)
        world["otherClient"] = {"id": other_client}
        for entry in spec["otherClientAccounts"]:
            account(entry, other_client)
    for entry in spec.get("transactions", []):
        target = world[entry["account"]]
        body = {"id": new_transaction_id(), "clientId": target["clientId"], "accountId": target["id"],
                "date": today(), "type": entry["type"], "amount": entry["amount"], "currency": entry["currency"]}
        _create(api, "/transactions", body)
        world[entry.get("alias") or body["id"]] = body
    return world


def resolve(value: Any, world: dict[str, dict[str, Any]]) -> Any:
    """Replace {{alias.field}} tokens everywhere in a JSON-like value."""
    if isinstance(value, str):
        return _TOKEN.sub(lambda match: str(world[match.group(1)][match.group(2)]), value)
    if isinstance(value, list):
        return [resolve(item, world) for item in value]
    if isinstance(value, dict):
        return {key: resolve(item, world) for key, item in value.items()}
    return value
