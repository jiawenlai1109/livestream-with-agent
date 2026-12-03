"""Closed evidence and read-only candidate projection for the model."""

import re
from dataclasses import dataclass

from agent_domains.order import analyze as diagnose_order

EVENT_ID = re.compile(r"[A-Za-z0-9_-]{1,100}")
ORDER_ID = re.compile(r"[A-Za-z0-9_-]{1,36}")
OBSERVATIONS = {
    "CONFIRMED_INCONSISTENCY": ("已确认记录不一致", "请业务或财务人员核对列出的差异记录。"),
    "POSSIBLE_DELIVERY": ("可能存在交付异常", "核对原始事件、消费记录和对应业务效果。"),
    "POSSIBLE_BUSINESS_OR_CHANNEL": ("需核查业务或支付渠道", "核对订单期限和渠道结果。"),
    "NORMAL_GRACE": ("仍在等待期", "到期后再次核对业务记录。"),
    "NORMAL": ("当前订单记录一致", "如用户仍有异议，核对订单标识和交易时间。"),
    "UNKNOWN": ("现有证据不足", "请补齐查询条件或原始业务记录。"),
    "PUBLISH_EXHAUSTED": ("发布重试耗尽", "优先核对发布端错误记录。"),
    "PUBLISH_PENDING": ("消息待发布", "核对下次发布重试及其结果。"),
    "CONSUMER_FAILURE": ("消费失败", "优先核对消费端失败记录和业务落账。"),
    "ORPHAN_CONSUMER_FAILURE": ("有消费失败记录，缺少原始事件", "核对消费记录对应的原始事件。"),
    "DELIVERY_UNCONFIRMED": ("已发布，消费尚未确认", "补查消费记录和实际业务结果。"),
    "NO_ORIGINAL": ("没查到原始事件", "先核对查询标识，发布和消费结果仍待证实。"),
    "CONSUMED": ("已有消费记录", "独立核对对应业务记录是否落账。"),
    "BIZ_COMPLETE": ("已有完整统计", "按相同统计口径和时间边界比较指标。"),
    "BIZ_PARTIAL": ("经营统计有缺口", "先核对缺失的支付事件，再汇总金额。"),
    "LOCAL_ONLY": ("系统证据仅覆盖当前节点", "结合其他节点和历史监控排查。"),
    "DATABASE_DOWN": ("当前节点数据库就绪检查失败", "优先核对本节点至数据库的连接。"),
    "TRACE_INCOMPLETE": ("补查结果不完整", "保留原诊断，人工检查对应原始记录。"),
}
ORDER_CLASSES = {"CONFIRMED_INCONSISTENCY", "POSSIBLE_DELIVERY", "POSSIBLE_BUSINESS_OR_CHANNEL", "NORMAL_GRACE", "NORMAL", "UNKNOWN"}
MQ_CLASSES = {"PUBLISH_EXHAUSTED", "PUBLISH_PENDING", "CONSUMER_FAILURE", "ORPHAN_CONSUMER_FAILURE", "DELIVERY_UNCONFIRMED", "NO_ORIGINAL", "CONSUMED", "NORMAL_GRACE", "UNKNOWN"}
FOLLOW_UP_CLASSES = {"PUBLISH_EXHAUSTED", "CONSUMER_FAILURE", "ORPHAN_CONSUMER_FAILURE", "DELIVERY_UNCONFIRMED", "UNKNOWN", "NO_ORIGINAL"}
BIZ_FIELDS = ("gift_net_coins", "host_net_income_coins", "recharge_paid_fen", "seckill_paid_gmv_fen")
BACKLOG_FIELDS = ("outbox_pending", "outbox_dead", "consumer_dead", "compensation_open", "reconciliation_open")
LABELS = {
    "order_type": "订单类型", "payment": "匹配付款", "expected_coins": "应到账金币", "ledger_coins": "实际钱包变动金币",
    "order_coins": "订单金币", "entitlement": "权益记录", "publish": "发布状态", "publish_attempts": "发布尝试次数",
    "consumer_attempts": "消费失败次数", "consume_confirmation": "消费确认", "database": "本机数据库就绪",
    "gift_net_coins": "礼物净额（金币）", "host_net_income_coins": "主播净收入（金币）",
    "recharge_paid_fen": "充值实付（分）", "seckill_paid_gmv_fen": "秒杀支付成交额（分）",
    "outbox_pending": "待发布数", "outbox_dead": "发布耗尽数", "consumer_dead": "多次消费失败数",
    "compensation_open": "待补偿数", "reconciliation_open": "待对账数",
}
VALUES = {
    "gift": "礼物", "recharge": "充值", "seckill": "秒杀", "DEAD": "重试耗尽", "PENDING": "待发布",
    "SENT": "已发布", "UP": "通过", "DOWN": "失败", "RECORDED": "有记录",
    "NOT_OBSERVED": "尚无记录", "MATCHED": "平台记录匹配",
}


def obj(value):
    return value if isinstance(value, dict) else {}


def rows(value):
    return [row for row in value if isinstance(row, dict)] if isinstance(value, list) else []


def integer(value):
    return value if type(value) is int and abs(value) <= 9_007_199_254_740_991 else None


def order_facts(row):
    data = obj(row.get("data"))
    order = next(iter(rows(data.get("order"))), {})
    kind = data.get("kind")
    facts = {"order_type": kind} if kind in ("gift", "recharge", "seckill") else {}
    if data.get("complete") is False:
        return facts
    if kind == "gift":
        facts["order_coins"] = integer(order.get("total_coins"))
    if kind == "recharge":
        facts["expected_coins"] = integer(order.get("credited_coins"))
    if kind in ("gift", "recharge"):
        entry_type = "GIFT" if kind == "gift" else "RECHARGE"
        amounts = [integer(entry.get("delta_coins")) for entry in rows(data.get("ledger"))[:100]
                   if entry.get("entry_type") == entry_type]
        facts["ledger_coins"] = integer(sum(amounts)) if amounts and all(value is not None for value in amounts) else None
    if kind in ("seckill", "recharge"):
        amount = integer(order.get("amount_fen" if kind == "seckill" else "payable_fen"))
        currency = order.get("currency") if kind == "seckill" else "CNY"
        if amount is not None and currency and any(payment.get("outcome") == "OK"
                and payment.get("result") == "SUCCEEDED" and payment.get("currency") == currency
                and payment.get("amount_fen") == amount for payment in rows(data.get("payments"))[:100]):
            facts["payment"] = "MATCHED"
    if kind == "seckill" and order:
        facts["entitlement"] = "RECORDED" if rows(data.get("entitlement")) else "NOT_OBSERVED"
    return facts


def message_facts(data):
    status = data.get("status")
    return {
        "publish": status if status in ("DEAD", "PENDING", "SENT") else None,
        "publish_attempts": integer(data.get("attempts")),
        "consumer_attempts": integer(data.get("consumer_attempts")),
        "consume_confirmation": ("RECORDED" if data["consumed_at"] else "NOT_OBSERVED") if "consumed_at" in data else None,
    }


def allowed_event(scope, data):
    event = data.get("event_id")
    if not isinstance(event, str) or not EVENT_ID.fullmatch(event):
        return None
    if set(scope) == {"eventId"}:
        return event if scope["eventId"] == event else None
    if set(scope) == {"aggregateId"}:
        return event if scope["aggregateId"] == data.get("aggregate_id") else None
    # Only accept event IDs discovered by the original, scoped failure-list query.
    if set(scope) in ({"kind"}, {"kind", "from", "to"}) and scope["kind"] in ("PUBLISH", "CONSUMER"):
        return event
    return None


@dataclass(frozen=True)
class FollowUp:
    tool: str
    filters: dict
    label: str


def order_option(scope, item):
    data = obj(item.get("data"))
    order_id, kind = data.get("order_id"), data.get("kind")
    if not isinstance(order_id, str) or not ORDER_ID.fullmatch(order_id) or kind != scope.get("kind"):
        return None
    if set(scope) == {"kind", "orderId"} and scope["orderId"] == order_id:
        return FollowUp("get_order_diagnostics", {"kind": kind, "orderId": order_id}, "复核本任务的一笔订单")
    if (set(scope) == {"kind", "orderIds"} and isinstance(scope["orderIds"], list)
            and order_id in scope["orderIds"]):
        return FollowUp("get_order_diagnostics", {"kind": kind, "orderId": order_id}, "复核本任务的一笔订单")
    return None


@dataclass(frozen=True)
class Fact:
    domain: str
    finding: str
    values: dict

    def transport(self):
        return {"domain": self.domain, "finding": self.finding, "values": self.values}

    def display(self):
        details = [f"{LABELS[key]} {VALUES.get(value, value) if value is not None else '不可用'}"
                   for key, value in self.values.items()]
        return "，".join(details) or OBSERVATIONS[self.finding][0]


def collect(domain, result, filters, allowed):
    reports = obj(result.get("reports")) if domain == "MULTI" else {domain: result}
    scopes = {row.get("domain"): obj(row.get("filters")) for row in rows(obj(filters).get("domains"))} if domain == "MULTI" else {domain: obj(filters)}
    facts, options = {}, {}
    for name, raw in reports.items():
        report = obj(raw)
        evidence, metrics = rows(report.get("evidence")), obj(report.get("metrics"))
        if name == "ORDER":
            for item in evidence[:3]:
                verdict = item.get("classification")
                if verdict in ORDER_CLASSES:
                    ref = f"E{len(facts)+1}"
                    facts[ref] = Fact(name, verdict, order_facts(item))
                    if "get_order_diagnostics" in allowed and verdict in {
                            "CONFIRMED_INCONSISTENCY", "POSSIBLE_DELIVERY", "POSSIBLE_BUSINESS_OR_CHANNEL", "UNKNOWN"}:
                        candidate = order_option(scopes.get(name, {}), item)
                        if candidate:
                            options[ref] = candidate
        elif name == "MQ":
            for item in evidence[:3]:
                verdict = item.get("classification")
                if verdict not in MQ_CLASSES:
                    continue
                data = obj(item.get("data"))
                ref = f"E{len(facts)+1}"
                facts[ref] = Fact(name, verdict, message_facts(data))
                if "get_event_trace" in allowed and verdict in FOLLOW_UP_CLASSES:
                    event = allowed_event(scopes.get(name, {}), data)
                    if event:
                        options[ref] = FollowUp("get_event_trace", {"eventId": event}, "复核本任务的一条原始消息")
        elif name == "SYS" and evidence:
            readiness = obj(evidence[0].get("readiness")).get("status")
            backlog = obj(metrics.get("database_backlog"))
            values = {key: None if obj(backlog[key]).get("capped") else integer(obj(backlog[key]).get("count"))
                      for key in BACKLOG_FIELDS if key in backlog}
            if readiness in ("UP", "DOWN"):
                values["database"] = readiness
            facts[f"E{len(facts)+1}"] = Fact(name, "DATABASE_DOWN" if readiness == "DOWN" else "LOCAL_ONLY", values)
        elif name == "BIZ" and any(key in metrics for key in BIZ_FIELDS):
            values = {key: integer(metrics[key]) for key in BIZ_FIELDS if key in metrics}
            finding = "BIZ_COMPLETE" if report.get("status") == "SUCCEEDED" and None not in values.values() else "BIZ_PARTIAL"
            facts[f"E{len(facts)+1}"] = Fact(name, finding, values)
    return facts, options


def follow_up_fact(response, option):
    if option.tool == "get_order_diagnostics":
        items = rows(obj(response).get("items"))
        if (obj(response).get("complete") is not True or len(items) != 1
                or items[0].get("order_id") != option.filters["orderId"]
                or items[0].get("kind") != option.filters["kind"]):
            return Fact("ORDER", "TRACE_INCOMPLETE", {})
        report = diagnose_order(option.filters, lambda *_: response)
        row = next(iter(rows(report.get("evidence"))), {})
        verdict = row.get("classification")
        if report.get("status") != "SUCCEEDED" or verdict not in ORDER_CLASSES:
            return Fact("ORDER", "TRACE_INCOMPLETE", {})
        return Fact("ORDER", verdict, order_facts(row))
    event = option.filters["eventId"]
    if obj(response).get("complete") is not True:
        return Fact("MQ", "TRACE_INCOMPLETE", {})
    items = rows(response.get("items"))
    if not items:
        return Fact("MQ", "NO_ORIGINAL", {})
    if len(items) != 1 or items[0].get("event_id") != event:
        return Fact("MQ", "TRACE_INCOMPLETE", {})
    row = items[0]
    if row.get("consumed_at"):
        finding = "CONSUMED"
    elif (integer(row.get("consumer_attempts")) or 0) > 0:
        finding = "CONSUMER_FAILURE" if row.get("status") else "ORPHAN_CONSUMER_FAILURE"
    else:
        finding = {"DEAD": "PUBLISH_EXHAUSTED", "PENDING": "PUBLISH_PENDING",
                   "SENT": "DELIVERY_UNCONFIRMED"}.get(row.get("status"), "UNKNOWN")
    return Fact("MQ", finding, message_facts(row))

