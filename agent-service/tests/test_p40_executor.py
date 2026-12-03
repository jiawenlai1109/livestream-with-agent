"""Executor recovery against disposable PostgreSQL and synthetic Java responses."""
import os
import unittest
import uuid
import httpx
from agent_runtime.executor import step
from agent_runtime.store import Store

@unittest.skipUnless(os.getenv('AGENT_TEST_PG_DSN'), 'isolated PostgreSQL not configured')
class ActionExecutorTests(unittest.TestCase):
    def test_unknown_then_authoritative_receipt_then_verified(self):
        store=Store(os.environ['AGENT_TEST_PG_DSN']); store.migrate()
        action=str(uuid.uuid4()); worker=str(uuid.uuid4()); phase={'value':0,'posts':0}
        def handle(request):
            if request.url.path == '/internal/agent/v1/actions':
                return httpx.Response(200,json={'items':[action] if phase['value']==0 else []})
            if request.method == 'POST':
                phase['posts']+=1
                phase['value']=1
                raise httpx.ReadTimeout('synthetic lost response',request=request)
            if phase['value']==0:
                return httpx.Response(200,json={'actionId':action,'status':'APPROVED','receipt':None})
            return httpx.Response(200,json={'actionId':action,'status':'ACCEPTED','receipt':{'result':'QUEUED'},'verification':'VERIFIED' if phase['value']==2 else 'UNKNOWN'})
        with httpx.Client(base_url='http://java.test',transport=httpx.MockTransport(handle)) as client:
            self.assertTrue(step(store,client,worker))
            with store.connect() as c:
                row=c.execute('select * from agent_action_jobs where action_id=%s',(action,)).fetchone()
                self.assertEqual('UNKNOWN',row['state']);self.assertIsNone(row['receipt'])
                c.execute('update agent_action_jobs set next_attempt_at=now() where action_id=%s',(action,))
            self.assertTrue(step(store,client,worker))
            with store.connect() as c:
                row=c.execute('select * from agent_action_jobs where action_id=%s',(action,)).fetchone()
                self.assertEqual('QUEUED',row['state']);self.assertEqual('UNKNOWN',row['verification'])
                c.execute('update agent_action_jobs set next_attempt_at=now() where action_id=%s',(action,))
            phase['value']=2
            self.assertTrue(step(store,client,worker))
            with store.connect() as c:
                row=c.execute('select * from agent_action_jobs where action_id=%s',(action,)).fetchone()
                self.assertEqual('VERIFIED',row['state']);self.assertEqual('QUEUED',row['receipt'])
                self.assertEqual(1,phase['posts'])
                c.execute('delete from agent_action_jobs where action_id=%s',(action,))
