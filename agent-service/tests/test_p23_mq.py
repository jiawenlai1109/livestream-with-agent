import unittest
from agent_domains.mq import analyze


class MqTest(unittest.TestCase):
    def test_suggestion_only_after_verified_preview(self):
        row = {"event_id": "e1", "event_type": "seckill.entitlement.requested", "status": "DEAD"}
        calls = []
        def query(tool, filters):
            calls.append((tool, filters))
            if tool == "get_event_trace": return {"items": [row], "complete": True}
            if tool == "preview_outbox_replay": return {"items": [{"event_id": "e1", "state": "ELIGIBLE", "event_type": "seckill.entitlement.requested", "preview_fingerprint": "a" * 64}], "complete": True}
            return {"items": [{"available": False}], "complete": True}
        result = analyze({"eventId": "e1"}, query)
        self.assertEqual(result["evidence"][0]["classification"], "PUBLISH_EXHAUSTED")
        self.assertEqual(result["suggestions"][0]["action"], "OUTBOX_REPLAY")
        self.assertEqual([c[0] for c in calls], ["get_event_trace", "get_queue_metrics", "preview_outbox_replay"])
        self.assertEqual(result["status"], "PARTIAL")
        self.assertEqual(result["suggestions"][0]["previewFingerprint"], "a" * 64)

    def test_absent_and_unverified(self):
        def query(tool, filters):
            return {"items": [], "complete": True}
        result = analyze({"eventId": "missing"}, query)
        self.assertEqual(result["evidence"][0]["classification"], "NO_ORIGINAL")
        self.assertEqual(result["suggestions"], [])

    def test_multiple_candidates_window_and_orphan(self):
        calls=[]
        def query(tool, filters):
            calls.append(tool)
            if tool == "list_reliability_issues": return {"complete": True, "items": [{"event_id": "a", "event_type": "seckill.entitlement.requested", "status": "DEAD"}, {"event_id": "b", "event_type": "seckill.entitlement.requested", "status": "DEAD"}, {"event_id": "orphan", "consumer_attempts": 5}]}
            return {"complete": True, "items": [{"available": False}]}
        result=analyze({"kind": "CONSUMER", "from": "2026-01-01T00:00:00Z", "to": "2026-01-02T00:00:00Z"}, query)
        self.assertEqual(result["suggestions"], [])
        self.assertEqual(result["evidence"][2]["classification"], "ORPHAN_CONSUMER_FAILURE")
        self.assertNotIn("preview_outbox_replay", calls)
        self.assertTrue(any("narrow" in x for x in result["limitations"]))
        with self.assertRaises(ValueError): analyze({"eventId": "a", "kind": "PUBLISH"}, query)

    def test_consumer_failure_and_truncation(self):
        def query(tool, filters):
            if tool == "list_reliability_issues": return {"items": [{"event_id": "x", "status": "SENT", "consumer_attempts": 5}], "complete": False}
            return {"items": [{"available": False}], "complete": True}
        result = analyze({"kind": "CONSUMER"}, query)
        self.assertEqual(result["status"], "PARTIAL")
        self.assertEqual(result["evidence"][0]["classification"], "CONSUMER_FAILURE")
        self.assertEqual(result["suggestions"], [])
