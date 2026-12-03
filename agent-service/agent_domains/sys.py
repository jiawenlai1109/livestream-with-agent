"""Evidence-limited, read-only system diagnosis."""
from datetime import datetime, timedelta


def analyze(filters, query):
    if not isinstance(filters, dict) or set(filters) not in (set(), {"from", "to"}, {"from", "to", "roomId", "sessionId"}):
        raise ValueError("expected empty filters or from/to")
    if filters:
        try:
            if any(not isinstance(filters[k], str) or not filters[k].endswith("Z") for k in ("from", "to")):
                raise ValueError()
            start, end = (datetime.fromisoformat(filters[k][:-1] + "+00:00") for k in ("from", "to"))
            if not timedelta(0) < end - start <= timedelta(days=31):
                raise ValueError()
            if "roomId" in filters:
                if any(not isinstance(filters[k], str) or not filters[k].strip() or len(filters[k]) > 36 for k in ("roomId", "sessionId")) or end-start > timedelta(minutes=30) or start.microsecond or end.microsecond or start.year < 1970:
                    raise ValueError()
        except (ValueError, TypeError, OverflowError) as exc:
            raise ValueError("expected UTC window up to 31 days") from exc
    result = query("get_system_snapshot", dict(filters))
    if not isinstance(result, dict) or not isinstance(result.get("items"), list):
        return {"status":"PARTIAL", "summary":"System evidence is unavailable.", "evidence":[], "metrics":{}, "limitations":["The source did not return usable evidence."]}
    items = result["items"]
    if len(items) != 1 or not isinstance(items[0], dict) or not isinstance(items[0].get("metrics"), dict):
        return {"status":"PARTIAL", "summary":"System evidence is unavailable for this request.", "evidence":[], "metrics":{}, "limitations":result.get("limitations", ["The source returned no usable snapshot."])}
    row = items[0]
    limitations = row.get("limitations", [])
    if not isinstance(limitations, list):
        limitations = ["Source limitations are unavailable."]
    readiness = row.get("readiness", {})
    summary = "Database readiness check failed; inspect database connectivity." if isinstance(readiness, dict) and readiness.get("status") == "DOWN" else "Local process snapshot; further evidence is needed for system-wide diagnosis."
    return {"status":"SUCCEEDED" if result.get("complete") is True else "PARTIAL", "summary":summary,
            "evidence":[{"tool_id":"get_system_snapshot", "observed_at":row.get("observed_at"), "scope":row.get("scope"), "process_epoch":row.get("process_epoch"), "readiness":readiness}],
            "metrics":row["metrics"], "limitations":limitations}
