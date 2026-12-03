import re
from threading import Lock
from urllib.parse import quote, urlsplit
import httpx

SAFE_ID = re.compile(r"^[A-Za-z0-9_.:-]{1,128}$")


class JavaClient:
    def __init__(self, base, token, max_queries=12, transport=None):
        parsed = urlsplit(base)
        if parsed.scheme not in ("http", "https") or not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment or parsed.path not in ("", "/"):
            raise ValueError("Java base must be a fixed HTTP(S) origin")
        self.client = httpx.Client(base_url=base.rstrip("/"), headers={"Authorization": "Bearer " + token}, timeout=5, follow_redirects=False, transport=transport)
        self.max_queries = max_queries
        self.count = 0
        self.lock = Lock()

    @staticmethod
    def _id(value):
        if not isinstance(value, str) or not SAFE_ID.fullmatch(value):
            raise ValueError("invalid identifier")
        return quote(value, safe="")

    def context(self, task_id):
        r = self.client.get(f"/internal/agent/v1/tasks/{self._id(task_id)}/context")
        r.raise_for_status()
        return r.json()

    def query(self, task_id, grant_id, tool_id, filters):
        with self.lock:
            if self.count >= self.max_queries:
                raise RuntimeError("query budget exhausted")
            self.count += 1
        r = self.client.post(f"/internal/agent/v1/tasks/{self._id(task_id)}/queries/{self._id(tool_id)}", json={"grantId": grant_id, "filters": filters})
        r.raise_for_status()
        return r.json()

    def register_replay_draft(self, task_id, grant_id, event_id, fingerprint):
        # Fixed deterministic post-processing; never exposed to a model as a tool.
        import hashlib
        key = hashlib.sha256(f'{task_id}\n{grant_id}\n{event_id}\n{fingerprint}'.encode()).hexdigest()
        body = {'grantId': grant_id, 'proposalKey': key, 'type': 'OUTBOX_REPLAY',
                'eventId': event_id, 'eventType': 'seckill.entitlement.requested',
                'previewFingerprint': fingerprint, 'evidenceRefs': []}
        r = self.client.post(f'/internal/agent/v1/tasks/{self._id(task_id)}/actions', json=body)
        r.raise_for_status()
        return r.json()
