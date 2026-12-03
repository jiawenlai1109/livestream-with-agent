"""Read-only, bounded delivery diagnostics; never executes recovery."""
from datetime import datetime, timedelta, timezone
import re


def analyze(filters, query):
    if not isinstance(filters, dict) or set(filters) not in ({"eventId"}, {"aggregateId"}, {"kind"}, {"kind", "from", "to"}):
        raise ValueError("one eventId, aggregateId or kind with optional window required")
    key = "kind" if "kind" in filters else next(iter(filters))
    value = filters[key]
    if key not in {"eventId", "aggregateId", "kind"} or (key == "kind" and value not in ("PUBLISH", "CONSUMER")):
        raise ValueError("invalid diagnostic filter")
    if key in {"eventId", "aggregateId"}:
        if not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,100}", value):
            raise ValueError("invalid ID")
        tool = "get_event_trace"
    elif key == "kind" and value in {"PUBLISH", "CONSUMER"}:
        tool = "list_reliability_issues"
    else:
        raise ValueError("invalid filter")
    if len(filters) == 3:
        try:
            a, b = (filters[k] for k in ("from", "to"))
            if not isinstance(a, str) or not isinstance(b, str) or not a.endswith("Z") or not b.endswith("Z"):
                raise ValueError()
            start, end = (datetime.fromisoformat(v[:-1] + "+00:00") for v in (a, b))
            if not timedelta(0) < end - start <= timedelta(days=31):
                raise ValueError()
        except (ValueError, TypeError):
            raise ValueError("invalid UTC window")
    response = query(tool, dict(filters))
    if not isinstance(response, dict) or not isinstance(response.get("items"), list):
        return {"status": "PARTIAL", "summary": "Delivery evidence unavailable.", "evidence": [], "metrics": {}, "limitations": ["The source did not return usable evidence."]}
    evidence, suggestions = [], []
    if key == "eventId" and not response["items"] and response.get("complete") is True:
        evidence.append({"classification": "NO_ORIGINAL", "data": {"event_id": value}})
    now = datetime.now(timezone.utc)
    for row in response["items"]:
        if not isinstance(row, dict):
            continue
        state = row.get("status")
        if row.get("status") is None and row.get("consumer_attempts"):
            classification = "ORPHAN_CONSUMER_FAILURE"
        elif row.get("consumed_at"):
            classification = "CONSUMED"
        elif row.get("consumer_attempts"):
            classification = "CONSUMER_FAILURE"
        elif state == "DEAD":
            classification = "PUBLISH_EXHAUSTED"
        elif state == "PENDING":
            classification = "PUBLISH_PENDING"
        elif state == "SENT":
            try:
                sent = datetime.fromisoformat(row["sent_at"].replace("Z", "+00:00"))
                age = now - sent
                classification = "NORMAL_GRACE" if timedelta(0) <= age <= timedelta(seconds=120) else "DELIVERY_UNCONFIRMED" if age > timedelta(seconds=120) else "UNKNOWN"
            except (KeyError, TypeError, ValueError):
                classification = "UNKNOWN"
        else:
            classification = "UNKNOWN"
        evidence.append({"classification": classification, "data": row})
    telemetry = query("get_queue_metrics", {})
    complete = response.get("complete") is True and (len(evidence) == len(response["items"]) or (key == "eventId" and not response["items"]))
    targets = [e for e in evidence if e["data"].get("event_type") == "seckill.entitlement.requested" and isinstance(e["data"].get("event_id"), str) and re.fullmatch(r"[A-Za-z0-9_-]{1,100}", e["data"]["event_id"]) and not e["data"].get("consumed_at") and e["data"].get("status") in {"SENT", "DEAD"} and (e["data"].get("status") == "DEAD" or (isinstance(e["data"].get("consumer_attempts"), int) and e["data"]["consumer_attempts"] >= 5) or e["data"].get("compensation_status") == "MANUAL")]
    limitations = ["The 120-second delivery grace is illustrative; configured recovery grace may differ.", "An inbox record confirms consumer transaction completion, not every downstream effect. Ready-message counts exclude unacknowledged deliveries.", "Evidence may change between reads; replay suggestions require a fresh operational check and do not execute an action."]
    if complete and len(targets) == 1:
        target = targets[0]
        event_id = target["data"]["event_id"]
        preview = query("preview_outbox_replay", {"eventId": event_id})
        items = preview.get("items") if isinstance(preview, dict) and preview.get("complete") is True else None
        if isinstance(items, list) and len(items) == 1 and isinstance(items[0], dict) and items[0].get("event_id") == event_id:
            item = items[0]
            target["replay_state"] = item.get("state")
            fingerprint = item.get("preview_fingerprint")
            if item.get("state") == "ELIGIBLE" and item.get("event_type") == "seckill.entitlement.requested" and isinstance(fingerprint, str) and re.fullmatch(r"[a-f0-9]{64}", fingerprint):
                suggestions.append({"action": "OUTBOX_REPLAY", "eventId": event_id, "eventType": item["event_type"], "previewFingerprint": fingerprint, "reason": "Original event and current conditions verified; recheck before execution."})
        else:
            complete = False
            limitations.append("Replay preview was unavailable.")
    elif len(targets) > 1:
        limitations.append("Multiple potential replay targets; narrow the request to one event ID.")
    telemetry_available = isinstance(telemetry, dict) and telemetry.get("complete") is True and isinstance(telemetry.get("items"), list) and len(telemetry["items"]) == 1 and isinstance(telemetry["items"][0], dict) and telemetry["items"][0].get("available") is True
    if not telemetry_available:
        limitations.append("Queue telemetry is disabled or unavailable for at least one queue.")
    return {"status": "SUCCEEDED" if complete and telemetry_available else "PARTIAL", "summary": "Bounded delivery evidence; publication, consumption and business effects are distinct.", "evidence": evidence, "metrics": {"events_examined": len(evidence), "queue_telemetry": telemetry}, "suggestions": suggestions, "limitations": limitations}
