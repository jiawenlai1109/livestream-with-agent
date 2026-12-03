import unittest
from datetime import datetime, timezone
from agent_domains.order import analyze
class OrderTests(unittest.TestCase):
    def test_paid_missing_entitlement(self):
        item={"kind":"seckill","order":[{"status":"PAID","amount_fen":100}],"payments":[{"outcome":"OK","result":"SUCCEEDED","currency":"CNY","amount_fen":100}],"entitlement":[]}
        r=analyze({"kind":"seckill","orderId":"o1"},lambda *a:{"items":[item],"complete":True})
        self.assertEqual("CONFIRMED_INCONSISTENCY",r["evidence"][0]["classification"])
    def test_gift_grace_and_incomplete(self):
        item={"kind":"gift","order":[{"total_coins":10,"created_at":datetime.now(timezone.utc).isoformat()}],"ledger":[{"entry_type":"GIFT","delta_coins":-10}],"income":[]}
        r=analyze({"kind":"gift","orderIds":["o1"]},lambda *a:{"items":[item],"complete":False})
        self.assertEqual("PARTIAL",r["status"]); self.assertEqual("UNKNOWN",r["evidence"][0]["classification"])
    def test_invalid_and_missing(self):
        with self.assertRaises(ValueError): analyze({"kind":"gift","orderIds":[]},lambda *a:None)
        r=analyze({"kind":"gift","orderId":"o1"},lambda *a:{"items":[{"kind":"gift","order":[]}],"complete":True})
        self.assertEqual("UNKNOWN",r["evidence"][0]["classification"])
    def test_reservation_only(self):
        r=analyze({"kind":"seckill","from":"2026-01-01T00:00:00Z","to":"2026-01-02T00:00:00Z"},lambda *a:{"items":[{"reservation_only":True,"order":[]}],"complete":True})
        self.assertEqual("POSSIBLE_BUSINESS_OR_CHANNEL",r["evidence"][0]["classification"])

    def test_entitlement_timing_and_consumption(self):
        now=datetime.now(timezone.utc).isoformat()
        item={"kind":"seckill","complete":True,"order":[{"status":"PAID","amount_fen":100,"currency":"USD","created_at":"2020-01-01T00:00:00Z"}],"payments":[{"outcome":"OK","result":"SUCCEEDED","currency":"USD","amount_fen":100,"created_at":now}],"entitlement":[],"outbox":[]}
        run=lambda:analyze({"kind":"seckill","orderId":"o1"},lambda *a:{"items":[item],"complete":True})["evidence"][0]["classification"]
        self.assertEqual("NORMAL_GRACE",run())
        item["outbox"]=[{"event_type":"seckill.entitlement.requested","consumed_at":now}]
        self.assertEqual("CONFIRMED_INCONSISTENCY",run())
    def test_refund_wallet_reversal(self):
        item={"kind":"gift","complete":True,"order":[{"total_coins":10}],"ledger":[{"entry_type":"GIFT","delta_coins":-10},{"entry_type":"GIFT_REFUND","delta_coins":9}],"refunds":[{"status":"REFUNDED","amount_coins":10}],"income":[{"amount_coins":10}],"reversals":[{"amount_coins":-10}]}
        r=analyze({"kind":"gift","orderId":"o1"},lambda *a:{"items":[item],"complete":True})
        self.assertEqual("CONFIRMED_INCONSISTENCY",r["evidence"][0]["classification"])
    def test_pending_and_closed(self):
        item={"kind":"seckill","complete":True,"order":[{"status":"CLOSED"}]}
        run=lambda:analyze({"kind":"seckill","orderId":"o1"},lambda *a:{"items":[item],"complete":True})["evidence"][0]["classification"]
        self.assertEqual("NORMAL",run())
        item["order"][0]={"status":"PENDING_PAYMENT","pay_by":"2099-01-01T00:00:00Z"}
        self.assertEqual("NORMAL_GRACE",run())
