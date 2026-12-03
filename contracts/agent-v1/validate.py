"""Validate the v1 OpenAPI contract, event schema and synthetic fixtures.

Requires jsonschema and openapi-spec-validator (existing project contract-review
environment can supply them). Does not contact Java, a database or RabbitMQ.
"""
import json
import re
from pathlib import Path

from jsonschema import Draft202012Validator, FormatChecker
from openapi_spec_validator import validate

ROOT = Path(__file__).resolve().parent
api, events, fixtures = [json.loads((ROOT / name).read_text(encoding="utf-8"))
                         for name in ("openapi.json", "events.schema.json", "fixtures.json")]

validate(api)
Draft202012Validator.check_schema(events)
event_validator = Draft202012Validator(events, format_checker=FormatChecker())

def api_check(value, schema):
    # Put local references into the same schema document for resolution.
    Draft202012Validator({**schema, "components": api["components"]},
                         format_checker=FormatChecker()).validate(value)

for fixture in fixtures["events"]:
    event_validator.validate(fixture)
    assert fixture["aggregateId"] == fixture["payload"]["taskId"]
assert len({f["eventType"] for f in fixtures["events"]}) == 8
for fixture in fixtures["invalidEvents"]:
    assert not event_validator.is_valid(fixture["event"]), fixture["name"]

for item in fixtures["http"]:
    matches = [ops for route, ops in api["paths"].items()
               if re.fullmatch(re.sub(r"\{[^}]+\}", "[^/]+", route), item["path"])]
    assert len(matches) == 1, item["path"]
    operation = matches[0][item["method"].lower()]
    query_parameters = [p for p in operation.get("parameters", []) if p.get("in") == "query"]
    if query_parameters or "query" in item:
        api_check(item.get("query", {}), {
            "type": "object",
            "properties": {p["name"]: p["schema"] for p in query_parameters},
            "required": [p["name"] for p in query_parameters if p.get("required")],
            "additionalProperties": False,
        })
    if "request" in item:
        api_check(item["request"], operation["requestBody"]["content"]["application/json"]["schema"])
    api_check(item["response"], operation["responses"][str(item["status"])]["content"]["application/json"]["schema"])
for fixture in fixtures["toolFilters"]:
    api_check(fixture["value"], {"$ref": "#/components/schemas/" + fixture["schema"]})
for report in fixtures["reports"]:
    api_check(report, {"$ref": "#/components/schemas/Report"})

print(f"PASS: OpenAPI 3.1; JSON Schema 2020-12; {len(fixtures['http'])} HTTP examples; "
      f"{len(fixtures['events'])} events; {len(fixtures['invalidEvents'])} invalid events; "
      f"{len(fixtures['toolFilters'])} tool filters; {len(fixtures['reports'])} report examples")
