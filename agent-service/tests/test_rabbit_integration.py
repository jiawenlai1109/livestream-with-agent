"""Real broker, private disposable queue, and isolated PostgreSQL only."""
import json
import os
import unittest
import uuid
from datetime import datetime, timezone
import pika
from agent_runtime.consumer import process_delivery, declare_topology
from agent_runtime.store import Store


@unittest.skipUnless(os.getenv('AGENT_TEST_PG_DSN') and os.getenv('AGENT_TEST_AMQP_URL'), 'isolated PostgreSQL and RabbitMQ not configured')
class RabbitTests(unittest.TestCase):
    def test_commit_before_ack_redelivery_and_quarantine(self):
        store = Store(os.environ['AGENT_TEST_PG_DSN'])
        store.migrate()
        conn = pika.BlockingConnection(pika.URLParameters(os.environ['AGENT_TEST_AMQP_URL']))
        channel = conn.channel()
        declare_topology(channel)
        queue = channel.queue_declare(queue='', exclusive=True, auto_delete=True).method.queue
        # Avoid sending test traffic to the canonical ingress binding.
        routing = 'test.' + uuid.uuid4().hex
        channel.queue_bind(queue=queue, exchange='livestream.agent.events', routing_key=routing)
        task_id, event_id = str(uuid.uuid4()), str(uuid.uuid4())
        body = json.dumps({'eventId': event_id, 'eventType': 'agent.task.requested', 'version': 1, 'aggregateId': task_id, 'occurredAt': datetime.now(timezone.utc).isoformat(), 'payload': {'taskId': task_id, 'grantId': 'g1'}}).encode()
        def publish(payload):
            channel.basic_publish('livestream.agent.events', routing, payload, pika.BasicProperties(delivery_mode=2))
        class ObservedChannel:
            def __init__(self): self.saw_commit = False
            def basic_ack(self, tag):
                with store.connect() as db:
                    self.saw_commit = bool(db.execute('SELECT 1 FROM agent_inbox WHERE event_id=%s', (event_id,)).fetchone() and db.execute('SELECT 1 FROM agent_jobs WHERE task_id=%s', (task_id,)).fetchone())
                channel.basic_ack(tag)
            def basic_nack(self, tag, requeue): channel.basic_nack(tag, requeue=requeue)
        observed = ObservedChannel()
        try:
            publish(body)
            method, _, message = channel.basic_get(queue, auto_ack=False)
            self.assertIsNotNone(method)
            # Simulate the crash window after durable transaction but before ACK.
            self.assertEqual(store.ingest(message), 'accepted')
            channel.basic_nack(method.delivery_tag, requeue=True)
            method, _, message = channel.basic_get(queue, auto_ack=False)
            self.assertTrue(method.redelivered)
            process_delivery(store, observed, method, message)
            self.assertTrue(observed.saw_commit)
            with store.connect() as db:
                self.assertEqual(db.execute('SELECT count(*) AS n FROM agent_inbox WHERE event_id=%s', (event_id,)).fetchone()['n'], 1)
                self.assertEqual(db.execute('SELECT wake_seq FROM agent_jobs WHERE task_id=%s', (task_id,)).fetchone()['wake_seq'], 1)
            poison = b'{invalid json'
            publish(poison)
            method, _, message = channel.basic_get(queue, auto_ack=False)
            process_delivery(store, observed, method, message)
            with store.connect() as db:
                self.assertGreaterEqual(db.execute("SELECT count(*) AS n FROM agent_quarantine WHERE reason='invalid_event'").fetchone()['n'], 1)
            self.assertIsNone(channel.basic_get(queue, auto_ack=False)[0])
        finally:
            conn.close()
            with store.connect() as c:
                c.execute('DELETE FROM agent_task_events WHERE task_id=%s', (task_id,))
                c.execute('DELETE FROM agent_jobs WHERE task_id=%s', (task_id,))
                c.execute('DELETE FROM agent_inbox WHERE task_id=%s', (task_id,))
                c.execute('DELETE FROM agent_tasks WHERE task_id=%s', (task_id,))


if __name__ == '__main__': unittest.main()
