import unittest
from agent_domains.sys import analyze

class P22Test(unittest.TestCase):
    def test_partial(self):
        row = {"scope":"local_process", "readiness":{"status":"DOWN"}, "metrics":{"socket":{}}, "limitations":["other nodes missing"]}
        result = analyze({}, lambda *args: {"items":[row], "complete":False})
        self.assertEqual("PARTIAL", result["status"])
        self.assertIn("failed", result["summary"])
        self.assertEqual("PARTIAL", analyze({}, lambda *args: None)["status"])
    def test_validation(self):
        with self.assertRaises(ValueError): analyze({"host":"arbitrary"}, None)
        with self.assertRaises(ValueError): analyze({"from":"2026-01-01T00:00:00Z","to":"2026-04-01T00:00:00Z"}, None)
        with self.assertRaises(ValueError): analyze({"roomId":"r","sessionId":"s","from":"2026-01-01T00:00:00Z","to":"2026-01-01T01:00:00Z"}, None)
        filters={"roomId":"r","sessionId":"s","from":"2026-01-01T00:00:00Z","to":"2026-01-01T00:10:00Z"}
        row={"metrics":{"chat_acceptance":{"acceptedChat":3,"complete":False}},"limitations":["local only"]}
        self.assertEqual(3,analyze(filters,lambda *args:{"items":[row],"complete":False})["metrics"]["chat_acceptance"]["acceptedChat"])
