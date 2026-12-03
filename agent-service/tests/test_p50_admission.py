"""Shared worker cap using only a disposable PostgreSQL database."""
import os, unittest, uuid
from concurrent.futures import ThreadPoolExecutor
from agent_runtime.store import Store

@unittest.skipUnless(os.getenv('AGENT_TEST_PG_DSN'), 'isolated PostgreSQL not configured')
class AdmissionTests(unittest.TestCase):
 def test_concurrent_claims_and_expired_slot(self):
  store=Store(os.environ['AGENT_TEST_PG_DSN']);store.migrate()
  prefix='000-admission-'+uuid.uuid4().hex
  ids=[prefix+'-'+str(i) for i in range(8)]
  with store.connect() as c:
   for task in ids:
    c.execute("insert into agent_tasks(task_id,status) values(%s,'QUEUED')",(task,))
    c.execute("insert into agent_jobs(task_id,state) values(%s,'READY')",(task,))
  with ThreadPoolExecutor(max_workers=8) as pool:
   claims=list(pool.map(lambda i:store.claim('cap-'+str(i),60,2),range(8)))
  got=[x for x in claims if x]
  self.assertEqual(2,len(got));self.assertTrue(all(x['task_id'] in ids for x in got))
  with self.assertRaises(RuntimeError):store.claim('mismatch',60,3)
  with store.connect() as c:c.execute("update agent_jobs set lease_until=now()-interval '1 second' where task_id=%s",(got[0]['task_id'],))
  recovered=store.claim('recovery',60,2)
  self.assertIsNotNone(recovered);self.assertEqual(got[0]['task_id'],recovered['task_id']);self.assertEqual(got[0]['fence']+1,recovered['fence'])
  self.assertIsNone(store.claim('third',60,2))
  with store.connect() as c:
   c.execute('delete from agent_task_events where task_id=any(%s)',(ids,))
   c.execute('delete from agent_jobs where task_id=any(%s)',(ids,))
   c.execute('delete from agent_tasks where task_id=any(%s)',(ids,))
