"""Deterministic reporting over the authorized business metrics tool."""
from datetime import datetime, timedelta, timezone


def analyze(filters, query):
    """Return evidence-backed metrics; query is the injected Java gateway adapter."""
    if not isinstance(filters, dict) or set(filters) != {"from", "to"}:
        raise ValueError("from and to are required")
    def parse(value):
        if not isinstance(value, str) or not value.endswith("Z"):
            raise ValueError("UTC RFC3339 timestamps required")
        try:
            result = datetime.fromisoformat(value[:-1] + "+00:00")
        except ValueError as exc:
            raise ValueError("UTC RFC3339 timestamps required") from exc
        if result.utcoffset() != timedelta(0):
            raise ValueError("UTC required")
        return result
    start, end = parse(filters["from"]), parse(filters["to"])
    if not timedelta(0) < end - start <= timedelta(days=31):
        raise ValueError("window must be positive and at most 31 days")
    result = query("get_business_metrics", dict(filters))
    if not isinstance(result, dict) or not isinstance(result.get("items"), list) or len(result["items"]) != 1:
        return {"status": "PARTIAL", "summary": "Business metrics are unavailable or incomplete.", "evidence": [], "metrics": {}, "limitations": ["The metrics source did not return one complete result."]}
    row = result["items"][0]
    if not isinstance(row, dict) or not isinstance(row.get("metrics"), dict):
        return {"status": "PARTIAL", "summary": "Business metrics are unavailable or incomplete.", "evidence": [], "metrics": {}, "limitations": ["The metrics source returned an invalid result."]}
    return {"status": "SUCCEEDED" if result.get("complete") is True else "PARTIAL", "summary": "Business metrics for the requested UTC window." if result.get("complete") is True else "Some paid metrics are unavailable because a paid order has no original event.", "evidence": [{"tool_id": "get_business_metrics", "from": filters["from"], "to": filters["to"], "complete": result.get("complete") is True, "sources": ["wallet_ledger", "outbox_events", "gift_orders", "recharge_orders", "seckill_orders", "anchor_income", "anchor_income_reversals", "seckill_refunds"], "missingPaidEvents": row.get("missingPaidEvents", {})}], "units": {key: ("CNY fen" if key.endswith("_fen") else "coins" if key.endswith("_coins") else "orders") for key in row["metrics"]}, "metrics": row["metrics"], "series": row.get("series", []), "rankings": row.get("rankings", {}), "limitations": ["Half-open UTC event-time window; refunds and income reversals may relate to earlier orders, and projected income may arrive late.", "Amounts in fen and coins are separate; seckill GMV and channel refunds include CNY only. Refunds can include duplicate or late channel charges, so they must not be subtracted from GMV.", "Daily series uses UTC boundaries; host ranking is top 10 by net event-time income. Room ranking is unavailable. Zero is an observed aggregate, not a completeness guarantee."]}
