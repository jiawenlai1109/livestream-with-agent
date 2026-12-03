import unittest
from agent_domains.biz import analyze

class BusinessAnalysisTest(unittest.TestCase):
    def test_contract_and_partial(self):
        filters = {"from":"2026-01-01T00:00:00Z", "to":"2026-01-02T00:00:00Z"}
        calls = []
        def query(tool, f):
            calls.append((tool, f))
            return {"items":[{"metrics":{"gift_net_coins":-10}}],"complete":True}
        result = analyze(filters, query)
        self.assertEqual(calls, [("get_business_metrics", filters)])
        self.assertEqual(result["metrics"]["gift_net_coins"], -10)
        self.assertEqual(result["status"], "SUCCEEDED")
        self.assertEqual(analyze(filters, lambda *_: {"items":[], "complete":False})["status"], "PARTIAL")
    def test_missing_event_preserves_known_metrics(self):
        filters = {"from":"2026-01-01T00:00:00Z", "to":"2026-01-02T00:00:00Z"}
        payload = {"items":[{"metrics":{"gift_net_coins":-4,"recharge_paid_fen":None},"missingPaidEvents":{"recharge":1}}],"complete":False}
        report = analyze(filters, lambda *_: payload)
        self.assertEqual(report["status"], "PARTIAL")
        self.assertEqual(report["metrics"]["gift_net_coins"], -4)
        self.assertIsNone(report["metrics"]["recharge_paid_fen"])
        self.assertEqual(report["units"]["gift_net_coins"], "coins")
        self.assertEqual(report["evidence"][0]["missingPaidEvents"]["recharge"], 1)
    def test_reject_bad_windows_before_query(self):
        for filters in ({"from":"2026-01-01T00:00:00+08:00","to":"2026-01-02T00:00:00Z"}, {"from":"2026-01-01T00:00:00Z","to":"2026-02-02T00:00:00Z"}):
            with self.assertRaises(ValueError): analyze(filters, lambda *_: self.fail("called"))
if __name__ == "__main__": unittest.main()
