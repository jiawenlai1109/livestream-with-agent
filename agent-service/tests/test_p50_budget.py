"""Persistent budget tests against an explicitly isolated PostgreSQL database."""
import os
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from agent_runtime.store import Store

@unittest.skipUnless(os.getenv('AGENT_TEST_PG_DSN'), 'isolated PostgreSQL not configured')
class PersistentBudgetTests(unittest.TestCase):
    def test_concurrent_retries_version_and_fence(self):
        store=Store(os.environ['AGENT_TEST_PG_DSN']);store.migrate()
        task='budget-'+str(uuid.uuid4())
        with store.connect() as c:
            c.execute("insert into agent_tasks(task_id,status) values (%s,'QUEUED')",(task,))
            c.execute("insert into agent_jobs(task_id,state) values (%s,'READY')",(task,))
        job=store.claim('budget-worker',60)
        self.assertEqual(task,job['task_id'])
        with ThreadPoolExecutor(max_workers=8) as pool:
            results=list(pool.map(lambda _:store.spend_query(job,1,5),range(12)))
        self.assertEqual(5,results.count('CHARGED'));self.assertEqual(7,results.count('EXHAUSTED'))
        self.assertTrue(store.finish(job,'RETRY_WAIT',{}))
        with store.connect() as c:
            c.execute("update agent_jobs set available_at=now() where task_id=%s",(task,))
        retry=store.claim('next-worker',60)
        self.assertEqual('LEASE_LOST',store.spend_query(job,1,5))
        self.assertEqual('EXHAUSTED',store.spend_query(retry,1,30))
        self.assertEqual('CHARGED',store.spend_query(retry,2,5))
        with store.connect() as c:
            rows=c.execute('select context_version,used,max_queries from agent_query_budget_versions where task_id=%s order by context_version',(task,)).fetchall()
            self.assertEqual([(1,5,5),(2,1,5)],[(r['context_version'],r['used'],r['max_queries']) for r in rows])
            c.execute('delete from agent_query_budget_versions where task_id=%s',(task,))
            c.execute('delete from agent_task_events where task_id=%s',(task,))
            c.execute('delete from agent_jobs where task_id=%s',(task,))
            c.execute('delete from agent_tasks where task_id=%s',(task,))
