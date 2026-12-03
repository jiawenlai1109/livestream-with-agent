from datetime import datetime, timedelta, timezone


def analyze(filters, query):
    if not isinstance(filters, dict) or filters.get("kind") not in {"gift", "recharge", "seckill"}:
        raise ValueError("valid kind required")
    keys = set(filters)
    if keys == {"kind", "orderId"}:
        ids = [filters["orderId"]]
    elif keys == {"kind", "orderIds"}:
        ids = filters["orderIds"]
    elif keys == {"kind", "from", "to"}:
        ids = None
        try:
            start, end = (datetime.fromisoformat(filters[k].replace("Z", "+00:00")) for k in ("from", "to"))
            if not all(isinstance(filters[k], str) and filters[k].endswith("Z") for k in ("from", "to")) or not timedelta(0) < end-start <= timedelta(days=31):
                raise ValueError()
        except (ValueError, TypeError, AttributeError):
            raise ValueError("expected UTC window up to 31 days")
    else:
        raise ValueError("orderId, orderIds, or from/to required")
    if ids is not None and (not isinstance(ids, list) or not 1 <= len(ids) <= 20 or any(not isinstance(x, str) or not x or len(x)>36 or not all(c.isascii() and (c.isalnum() or c in "_-") for c in x) for x in ids) or len(set(ids)) != len(ids)):
        raise ValueError("expected 1 to 20 unique order IDs")
    response = query("get_order_diagnostics", dict(filters))
    if not isinstance(response, dict) or not isinstance(response.get("items"), list):
        return {"status":"NEEDS_MANUAL", "summary":"Order evidence unavailable.", "evidence":[], "metrics":{}, "limitations":["The source did not return usable evidence."]}
    evidence = []
    now = datetime.now(timezone.utc)
    def timestamp(value):
        try:
            return datetime.fromisoformat(value.replace("Z", "+00:00"))
        except (ValueError, AttributeError, TypeError):
            return None
    for item in response["items"]:
        if not isinstance(item, dict):
            continue
        orders = item.get("order", [])
        classification, reason = "UNKNOWN", "Insufficient evidence for a conclusion."
        if item.get("reservation_only"):
            classification, reason = "POSSIBLE_BUSINESS_OR_CHANNEL", "Reservation has no associated order; inspect its state and deadline."
        elif not orders:
            classification, reason = "UNKNOWN", "Order was not found."
        else:
            order = orders[0]
            kind = item.get("kind")
            try:
                age = now - datetime.fromisoformat(order["created_at"].replace("Z", "+00:00"))
            except (ValueError, KeyError, TypeError):
                age = None
            recent = age is not None and timedelta(0) <= age <= timedelta(seconds=120)
            if kind == "gift":
                ledger = sum(x.get("delta_coins", 0) for x in item.get("ledger", []) if x.get("entry_type") == "GIFT")
                if ledger != -order.get("total_coins", 0):
                    classification, reason = "CONFIRMED_INCONSISTENCY", "Gift debit differs from order amount."
                elif any(x.get("status") == "REFUNDED" for x in item.get("refunds", [])) and (
                    sum(x.get("delta_coins", 0) for x in item.get("ledger", []) if x.get("entry_type") == "GIFT_REFUND") != order.get("total_coins")
                    or any(x.get("amount_coins") != order.get("total_coins") for x in item.get("refunds", []) if x.get("status") == "REFUNDED")):
                    classification, reason = "CONFIRMED_INCONSISTENCY", "Refund amount or wallet reversal differs from order amount."
                elif not item.get("income"):
                    classification, reason = ("NORMAL_GRACE", "Income projection may still be in its 120-second grace period.") if recent else ("POSSIBLE_DELIVERY", "Income projection is absent; inspect original event delivery and consumer evidence.")
                else:
                    refunded = any(x.get("status") == "REFUNDED" for x in item.get("refunds", []))
                    net = sum(x.get("amount_coins", 0) for x in item.get("income", [])) + sum(x.get("amount_coins", 0) for x in item.get("reversals", []))
                    classification, reason = ("NORMAL", "Gift debit and net income match.") if net == (0 if refunded else order.get("total_coins")) else ("CONFIRMED_INCONSISTENCY", "Gift net income differs from expected amount.")
            elif order.get("status") == "PAID":
                amount = order.get("payable_fen") if kind == "recharge" else order.get("amount_fen")
                paid = any(p.get("outcome") == "OK" and p.get("result") == "SUCCEEDED" and p.get("currency") == ("CNY" if kind == "recharge" else order.get("currency")) and p.get("amount_fen") == amount for p in item.get("payments", []))
                if not paid:
                    classification, reason = "CONFIRMED_INCONSISTENCY", "Paid order lacks an accepted matching payment."
                elif kind == "seckill" and not item.get("entitlement"):
                    events = [e for e in item.get("outbox", []) if e.get("event_type") == "seckill.entitlement.requested"]
                    if any(e.get("consumed_at") for e in events):
                        classification, reason = "CONFIRMED_INCONSISTENCY", "Entitlement event was consumed but entitlement is absent."
                    else:
                        times = [timestamp(e.get("occurred_at")) for e in events]
                        times += [timestamp(p.get("created_at")) for p in item.get("payments", []) if p.get("outcome") == "OK" and p.get("result") == "SUCCEEDED" and p.get("currency") == order.get("currency") and p.get("amount_fen") == amount]
                        times = [t for t in times if t is not None]
                        if times and timedelta(0) <= now-min(times) <= timedelta(seconds=120):
                            classification, reason = "NORMAL_GRACE", "Entitlement delivery may still be in its 120-second grace period."
                        elif times:
                            classification, reason = "POSSIBLE_DELIVERY", "Entitlement is absent after the delivery grace period."
                        else:
                            classification, reason = "UNKNOWN", "Entitlement timing evidence is unavailable."
                elif kind == "recharge" and sum(x.get("delta_coins", 0) for x in item.get("ledger", []) if x.get("entry_type") == "RECHARGE") != order.get("credited_coins"):
                    classification, reason = "CONFIRMED_INCONSISTENCY", "Recharge credit differs from order."
                else:
                    classification, reason = "NORMAL", "Available paid-order evidence is consistent."
            elif order.get("status") == "PENDING_PAYMENT":
                deadline = timestamp(order.get("pay_by"))
                if deadline and now < deadline:
                    classification, reason = "NORMAL_GRACE", "Payment deadline has not passed."
                elif deadline:
                    classification, reason = "POSSIBLE_BUSINESS_OR_CHANNEL", "Payment deadline passed; check channel and expiry processing."
                else:
                    classification, reason = "UNKNOWN", "Payment deadline is unavailable."
            elif order.get("status") == "CLOSED":
                classification, reason = "NORMAL", "Order is closed; inspect refund and channel evidence for late payments."
            else:
                classification, reason = "UNKNOWN", "Unrecognized order status."
        if item.get("complete") is False or (response.get("complete") is not True and "complete" not in item):
            classification, reason = "UNKNOWN", "Evidence is truncated; no inconsistency can be confirmed."
        evidence.append({"classification":classification, "reason":reason, "data":item})
    complete = response.get("complete") is True and len(evidence) == len(response["items"])
    return {"status":"SUCCEEDED" if complete else "PARTIAL", "summary":"Order diagnostics from bounded read-only evidence.", "evidence":evidence, "metrics":{"orders_examined":len(evidence)}, "limitations":["A consistent snapshot across tables is not guaranteed; verify before operational action.", "No channel API, replay, personal identifiers, or credentials are accessed. Absence of evidence does not prove a channel outcome.", "The 120-second grace applies to gift income projection; refunds and asynchronous delivery can change after this read."]}
