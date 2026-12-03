"""Opt-in capability check for a configured provider. Uses synthetic reports only."""

import json
import sys
import time

from agent_runtime.model_assist import configured_assistant


SAMPLES = (
    ("充值账本对账", "ORDER", "已确认记录不一致", {
        "status": "SUCCEEDED",
        "evidence": [
            {"classification": "NORMAL", "data": {"kind": "gift"}},
            {"classification": "CONFIRMED_INCONSISTENCY", "data": {
                "kind": "recharge", "complete": True, "order": [{"credited_coins": 990}],
                "ledger": [{"entry_type": "RECHARGE", "delta_coins": 950}],
            }},
        ],
    }),
    ("消息排查优先级", "MQ", "发布重试耗尽", {
        "status": "SUCCEEDED",
        "evidence": [
            {"classification": "CONSUMED", "data": {"status": "SENT", "consumed_at": "2026-01-01T00:00:00Z"}},
            {"classification": "PUBLISH_EXHAUSTED", "data": {"status": "DEAD", "attempts": 8, "consumed_at": None}},
        ],
    }),
)


def evaluate(assistant):
    records = []
    for name, domain, expected, report in SAMPLES:
        answer = assistant.enhance(
            domain, report, {}, [], lambda *_: None, lambda: "CHARGED", time.monotonic() + 15,
        )
        records.append({
            "scenario": name,
            "request_ok": answer["status"] == "ENHANCED",
            "priority_matches": answer.get("title") == expected,
            "observed": answer.get("title") or answer.get("reason"),
            "calls": answer["calls"],
        })
    return records


def main():
    assistant = configured_assistant()
    if assistant is None or assistant.provider is None:
        print("模型未启用、证据外发未批准或接入配置不完整。没有发出请求。", file=sys.stderr)
        return 2
    records = evaluate(assistant)
    print(json.dumps(records, ensure_ascii=False, indent=2))
    return 0 if all(row["request_ok"] and row["priority_matches"] for row in records) else 1


if __name__ == "__main__":
    sys.exit(main())

