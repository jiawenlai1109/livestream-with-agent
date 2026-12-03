"""Run only against the isolated Agent test database."""
import json
import os
import unittest
import uuid
from datetime import datetime, timedelta, timezone
import httpx
from agent_runtime.config import Settings
from agent_runtime.store import Store
from agent_runtime.worker import run_one


@unittest.skipUnless(os.getenv('AGENT_TEST_PG_DSN'), 'isolated PostgreSQL not configured')
class RecoveryTests(unittest.TestCase):
    def test_expired_worker_cannot_persist_branch(self):
        store = Store(os.environ['AGENT_TEST_PG_DSN']); store.migrate()
        task = '000-p30-' + str(uuid.uuid4())
        event = {'eventId': str(uuid.uuid4()), 'eventType': 'agent.task.requested', 'version': 1, 'aggregateId': task,
                 'occurredAt': datetime.now(timezone.utc).isoformat(), 'payload': {'taskId': task, 'grantId': 'g1'}}
        store.ingest(json.dumps(event).encode())
        old = store.claim('old', 30)
        with store.connect() as c:
            c.execute("UPDATE agent_jobs SET lease_until=now()-interval '1 second' WHERE task_id=%s", (task,))
        successor = store.claim('new', 30)
        self.assertFalse(store.save_branch(old, 'context', 'BIZ', {'status': 'SUCCEEDED'}))
        self.assertTrue(store.save_branch(successor, 'context', 'BIZ', {'status': 'SUCCEEDED'}))
        self.assertTrue(store.finish(successor, 'SUCCEEDED', {}))

    def test_successful_branch_reused_only_for_same_context(self):
        store = Store(os.environ['AGENT_TEST_PG_DSN']); store.migrate()
        task = '000-p30-' + str(uuid.uuid4())
        context = {'taskId': task, 'status': 'QUEUED', 'domain': 'AUTO', 'grantId': 'g1', 'allowedTools': [], 'version': 1,
                   'expiresAt': (datetime.now(timezone.utc) + timedelta(hours=2)).isoformat(),
                   'filters': {'domains': [{'domain': 'BIZ', 'filters': {}}, {'domain': 'SYS', 'filters': {}}]}}
        calls = []
        def biz(f, q): calls.append('biz'); return {'status': 'SUCCEEDED', 'evidence': ['ok']}
        def sys(f, q): calls.append('sys'); return {'status': 'PARTIAL' if calls.count('sys') == 1 else 'SUCCEEDED'}
        settings = Settings(os.environ['AGENT_TEST_PG_DSN'], 'http://java.test', 'token', 'other')
        transport = httpx.MockTransport(lambda request: httpx.Response(200, json=context))
        for version in (1, 1, 2):
            context['version'] = version
            event = {'eventId': str(uuid.uuid4()), 'eventType': 'agent.task.requested', 'version': 1, 'aggregateId': task,
                     'occurredAt': datetime.now(timezone.utc).isoformat(), 'payload': {'taskId': task, 'grantId': 'g1'}}
            store.ingest(json.dumps(event).encode())
            self.assertTrue(run_one(store, settings, 'worker', {'BIZ': biz, 'SYS': sys}, transport))
        self.assertEqual(calls.count('biz'), 2)
        self.assertEqual(calls.count('sys'), 3)
        self.assertEqual(store.task(task)['status'], 'SUCCEEDED')
        self.assertTrue(any(e['kind'] == 'DOMAIN_STARTED' for e in store.events(task)))
