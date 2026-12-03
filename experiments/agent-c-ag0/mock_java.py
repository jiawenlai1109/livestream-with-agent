"""Local synthetic REST double. It never imports or contacts LiveStream."""
import json
import threading
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError
from urllib.parse import urlparse
from urllib.request import Request, build_opener, ProxyHandler


class MockJava:
    def __init__(self):
        self.lock = threading.RLock()
        self.actions = {}
        self.keys = {}
        self.counts = Counter()
        self.fail_once = set()
        self.drop_once = set()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), self.handler())
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.url = "http://127.0.0.1:" + str(self.server.server_port)

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()

    def handler(self):
        owner = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def respond(self, status, body):
                data = json.dumps(body).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_GET(self):
                self.handle_request()

            def do_POST(self):
                self.handle_request()

            def handle_request(self):
                role = self.headers.get("X-Synthetic-Role")
                n = int(self.headers.get("Content-Length", "0"))
                data = json.loads(self.rfile.read(n)) if n else {}
                path = self.path.split("/")[1:]
                with owner.lock:
                    # Fixed routes, synthetic roles, no arbitrary paths or business data.
                    if len(path) == 6 and path[:4] == ["internal", "agent", "v1", "tasks"]:
                        task, resource = path[4:]
                        if resource == "actions" and self.command == "POST" and role == "proposer":
                            expected = {"actionType": "OUTBOX_REPLAY",
                                        "eventType": "seckill.entitlement.requested",
                                        "eventId": "synthetic-event", "proposalKey": task + ":1"}
                            if data != expected:
                                return self.respond(409, {"error": "invalid_proposal"})
                            owner.counts[(task, "proposal_calls")] += 1
                            key = data["proposalKey"]
                            if key not in owner.keys:
                                aid = task + "-action"
                                owner.keys[key] = aid
                                owner.actions[aid] = dict(task=task, actionId=aid,
                                                          state="DRAFT", effect=0)
                                owner.counts[(task, "proposals_created")] += 1
                            return self.respond(200, owner.actions[owner.keys[key]])
                    if len(path) == 7 and path[:4] == ["internal", "agent", "v1", "tasks"]:
                        task, resource, tool = path[4:]
                        if resource == "queries" and role == "read" and self.command == "POST":
                            if tool not in {"business", "order", "mq", "verify"}:
                                return self.respond(403, {"error": "tool_denied"})
                            owner.counts[(task, tool)] += 1
                            if (task, tool) in owner.fail_once:
                                owner.fail_once.remove((task, tool))
                                return self.respond(503, {"error": "synthetic_transient"})
                            payload = {"business": {"giftCoins": 80, "unit": "coins"},
                                       "order": {"status": "PAID", "entitlement": False},
                                       "mq": {"eventId": "synthetic-event", "state": "DEAD"},
                                       "verify": {"entitlements": owner.actions.get(task + "-action", {}).get("effect", 0)}}
                            return self.respond(200, payload[tool])
                    if len(path) in (5, 6) and path[:4] == ["internal", "agent", "v1", "actions"]:
                        aid = path[4]
                        action = owner.actions.get(aid)
                        if action is None:
                            return self.respond(404, {"error": "missing"})
                        task = action["task"]
                        if len(path) == 5 and self.command == "GET" and role in {"read", "executor"}:
                            return self.respond(200, action)
                        if len(path) == 6 and self.command == "POST":
                            op = path[5]
                            if op == "submit" and role == "human-operator" and action["state"] == "DRAFT":
                                action["state"] = "PENDING_REVIEW"
                                return self.respond(200, action)
                            if op == "decision" and role == "human-admin":
                                decision = data.get("decision")
                                target = {"APPROVE": "APPROVED", "REJECT": "REJECTED"}.get(decision)
                                if not target or action["state"] not in {"PENDING_REVIEW", target}:
                                    return self.respond(409, {"error": "decision_conflict"})
                                action["state"] = target
                                return self.respond(200, action)
                            if op == "execute":
                                if role != "executor" or action["state"] not in {"APPROVED", "ACCEPTED"}:
                                    return self.respond(403, {"error": "denied"})
                                owner.counts[(task, "execute_calls")] += 1
                                if action["state"] == "APPROVED":
                                    action["state"] = "ACCEPTED"
                                    action["effect"] = 1
                                    owner.counts[(task, "effects")] += 1
                                if task in owner.drop_once:
                                    owner.drop_once.remove(task)
                                    self.close_connection = True
                                    return
                                return self.respond(200, action)
                    return self.respond(403, {"error": "denied"})
        return Handler


class Rest:
    def __init__(self, base):
        parsed = urlparse(base)
        assert parsed.scheme == "http" and parsed.hostname == "127.0.0.1" and parsed.port
        self.base = base
        self.opener = build_opener(ProxyHandler({}))

    def call(self, role, path, data=None):
        assert path.startswith("/internal/agent/v1/")
        r = Request(self.base + path,
                    data=None if data is None else json.dumps(data).encode(),
                    headers={"Content-Type": "application/json", "X-Synthetic-Role": role})
        with self.opener.open(r, timeout=8) as response:
            return json.load(response)

    def read(self, task, tool):
        return self.call("read", f"/internal/agent/v1/tasks/{task}/queries/{tool}", {})

    def propose(self, task):
        return self.call("proposer", f"/internal/agent/v1/tasks/{task}/actions",
                         {"actionType": "OUTBOX_REPLAY", "eventType": "seckill.entitlement.requested",
                          "eventId": "synthetic-event", "proposalKey": task + ":1"})

    def status(self, action, role="read"):
        return self.call(role, f"/internal/agent/v1/actions/{action}")

    def act(self, action, role, op, body=None):
        return self.call(role, f"/internal/agent/v1/actions/{action}/{op}", body or {})
