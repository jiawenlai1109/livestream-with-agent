"""Opt-in isolated PostgreSQL integration tests; requires AGENT_TEST_PG_DSN."""
import json
import os
import unittest
import uuid
import httpx
from datetime import datetime, timezone, timedelta
from agent_runtime.store import Store
from agent_runtime.config import Settings
from agent_runtime.worker import run_one


@unittest.skipUnless(os.getenv('AGENT_TEST_PG_DSN'), 'isolated PostgreSQL not configured')
class PostgresTests(unittest.TestCase):
    def setUp(self):
        self.store = Store(os.environ['AGENT_TEST_PG_DSN'])
        self.store.migrate()
        # Sort ahead of unrelated work in the dedicated test database.
        self.task = '000-test-' + str(uuid.uuid4())

    def event(self, event_id):
        return {'eventId': event_id, 'eventType': 'agent.task.requested', 'version': 1, 'aggregateId': self.task, 'occurredAt': datetime.now(timezone.utc).isoformat(), 'payload': {'taskId': self.task, 'grantId': 'g1'}}

    def test_dedup_fencing_wakeup_and_recovery(self):
        event = self.event(str(uuid.uuid4()))
        raw = json.dumps(event).encode()
        self.assertEqual(self.store.ingest(raw), 'accepted')
        self.assertEqual(self.store.ingest(raw), 'duplicate')
        event['payload']['grantId'] = 'other'
        self.assertEqual(self.store.ingest(json.dumps(event).encode()), 'quarantined')
        first = self.store.claim('old', 30)
        self.assertEqual(first['task_id'], self.task)
        wake = self.event(str(uuid.uuid4()))
        self.store.ingest(json.dumps(wake).encode())
        with self.store.connect() as c:
            c.execute("UPDATE agent_jobs SET lease_until=now()-interval '1 second' WHERE task_id=%s", (self.task,))
        second = self.store.claim('new', 30)
        self.assertGreater(second['fence'], first['fence'])
        self.assertFalse(self.store.finish(first, 'SUCCEEDED', {}))
        self.assertTrue(self.store.finish(second, 'SUCCEEDED', {'value': 1}))
        self.assertEqual(self.store.task(self.task)['status'], 'SUCCEEDED')

    def test_checkpoint_reuse_and_changed_context(self):
        version = [1]
        calls = []
        def handler(filters, query):
            calls.append(filters)
            return {'status': 'complete', 'evidence': []}
        def upstream(request):
            return httpx.Response(200, json={'taskId': self.task, 'status': 'QUEUED', 'domain': 'BIZ', 'grantId': 'g1', 'allowedTools': [], 'version': version[0], 'expiresAt': (datetime.now(timezone.utc) + timedelta(hours=2)).isoformat(), 'filters': {}})
        settings = Settings(os.environ['AGENT_TEST_PG_DSN'], 'http://java.test', 'client', 'server')
        for current in (1, 1, 1, 2):
            version[0] = current
            self.store.ingest(json.dumps(self.event(str(uuid.uuid4()))).encode())
            self.assertTrue(run_one(self.store, settings, 'worker', {'BIZ': handler}, httpx.MockTransport(upstream)))
            self.assertEqual(self.store.task(self.task)['status'], 'SUCCEEDED')
        self.assertEqual(len(calls), 2)
        self.assertTrue(any(item['kind'] == 'ROUTED' for item in self.store.events(self.task)))
        self.assertTrue(any(item['kind'] == 'DOMAIN_COMPLETED' for item in self.store.events(self.task)))

    def test_auto_ambiguous_waits_and_valid_order_routes(self):
        context = {'taskId': self.task, 'status': 'QUEUED', 'domain': 'AUTO', 'grantId': 'g1', 'allowedTools': [], 'version': 1, 'expiresAt': (datetime.now(timezone.utc) + timedelta(hours=2)).isoformat(), 'filters': {}}
        settings = Settings(os.environ['AGENT_TEST_PG_DSN'], 'http://java.test', 'client', 'server')
        transport = httpx.MockTransport(lambda request: httpx.Response(200, json=context))
        calls = []
        def handler(filters, query):
            calls.append(filters)
            return {'status': 'complete'}
        for filters, expected in (({}, 'WAITING_INPUT'), ({'kind': 'gift', 'orderId': 'x'}, 'SUCCEEDED')):
            context['filters'] = filters
            context['version'] += 1
            self.store.ingest(json.dumps(self.event(str(uuid.uuid4()))).encode())
            self.assertTrue(run_one(self.store, settings, 'worker', {'ORDER': handler}, transport))
            self.assertEqual(self.store.task(self.task)['status'], expected)
        self.assertEqual(len(calls), 1)


if __name__ == '__main__': unittest.main()
