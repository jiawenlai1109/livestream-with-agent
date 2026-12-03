import json
import unittest
from datetime import datetime, timezone, timedelta
import httpx
from langgraph.checkpoint.memory import InMemorySaver
from agent_runtime.client import JavaClient
from agent_runtime.graph import build_graph, resolve
from agent_runtime.store import validate_event
from agent_runtime.worker import validate_expiry
from agent_runtime.router import route
from agent_runtime.config import Settings


class RuntimeTests(unittest.TestCase):
    def event(self):
        return {'eventId': 'e1', 'eventType': 'agent.task.requested', 'version': 1, 'aggregateId': 't1', 'occurredAt': datetime.now(timezone.utc).isoformat(), 'payload': {'taskId': 't1', 'grantId': 'g1'}}

    def test_envelope_rejects_unknown_and_payload_secrets(self):
        event = self.event()
        self.assertEqual(validate_event(event), event)
        event['version'] = 2
        with self.assertRaises(ValueError): validate_event(event)
        event = self.event()
        event['payload']['secret'] = 'x'
        with self.assertRaises(ValueError): validate_event(event)

    def test_direct_langgraph_and_bounded_query(self):
        requests = []
        def server(request):
            requests.append(request)
            return httpx.Response(200, json={'data': []})
        client = JavaClient('http://java.test', 'token', 1, httpx.MockTransport(server))
        def handler(filters, query):
            return {'status': 'SUCCEEDED', 'evidence': query('get_order_diagnostics', filters)}
        graph = build_graph(InMemorySaver(), lambda tool, filters: client.query('t1', 'g1', tool, filters), {'ORDER': handler})
        config = {'configurable': {'thread_id': 'test'}}
        state = graph.invoke({'graph_version': 1, 'domain': 'ORDER', 'filters': {'limit': 5}}, config)
        self.assertEqual(state['result']['status'], 'SUCCEEDED')
        self.assertEqual(json.loads(requests[0].content)['grantId'], 'g1')
        self.assertEqual(graph.get_state(config).values['result'], state['result'])
        successor = {'configurable': {'thread_id': 'successor'}}
        graph.update_state(successor, state, as_node='analyze')
        self.assertEqual(graph.get_state(successor).values['result'], state['result'])
        self.assertFalse(graph.get_state(successor).next)
        with self.assertRaises(RuntimeError): client.query('t1', 'g1', 'orders', {})
        with self.assertRaises(ValueError): JavaClient('http://java.test/path', 'x')
        with self.assertRaises(ValueError): JavaClient._id('../execute')

    def test_unsupported_domain_is_not_guessed(self):
        with self.assertRaises(ValueError): resolve('AUTO')

    def test_authoritative_two_hour_grant_and_expiry(self):
        validate_expiry((datetime.now(timezone.utc) + timedelta(hours=2)).isoformat())
        with self.assertRaises(ValueError): validate_expiry((datetime.now(timezone.utc) - timedelta(seconds=1)).isoformat())

    def test_structured_direct_and_fake_auto_routing(self):
        class Model:
            def __init__(self, result): self.result = result; self.seen = None
            def route(self, features): self.seen = features; return self.result
        model = Model({'domain': 'ORDER'})
        self.assertEqual(route('AUTO', {'kind': 'gift', 'orderId': 'sensitive-id'}, model), 'ORDER')
        self.assertEqual(model.seen, {'candidates': ['ORDER']})
        self.assertEqual(route('AUTO', {'from': 'start', 'to': 'end'}), 'BIZ')
        self.assertIsNone(route('AUTO', {'from': 'start'}))
        direct = Model({'domain': 'MQ', 'tool': 'execute'})
        self.assertEqual(route('BIZ', {}, direct), 'BIZ')
        self.assertIsNone(direct.seen)
        with self.assertRaises(ValueError): route('AUTO', {'kind': 'gift', 'orderId': 'x'}, direct)
        with self.assertRaises(ValueError): route('AUTO', {'kind': 'gift', 'orderId': 'x'}, Model({'domain': 'BIZ'}))
        self.assertEqual(Settings('x', 'x', 'x', 'x').max_queries, 12)


if __name__ == '__main__': unittest.main()
