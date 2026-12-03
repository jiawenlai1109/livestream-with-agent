import unittest
from threading import Barrier
from langgraph.checkpoint.memory import InMemorySaver
from agent_runtime.graph import build_multi_graph, build_graph, validate_plan, BudgetExhausted
from agent_runtime.router import route


class OrchestratorTests(unittest.TestCase):
    def plan(self):
        return {'domains': [{'domain': 'BIZ', 'filters': {'from': 'a', 'to': 'b'}}, {'domain': 'MQ', 'filters': {'eventId': 'e'}}]}

    def test_plan_must_be_explicit_unique_and_bounded(self):
        self.assertEqual(route('AUTO', self.plan()), 'MULTI')
        self.assertEqual(route('AUTO', {'eventId': 'e'}), 'MQ')
        for value in ({'domains': []}, {'domains': [self.plan()['domains'][0]] * 2}, {'domains': self.plan()['domains'], 'extra': True}):
            with self.assertRaises(ValueError): validate_plan(value)

    def test_partial_whitelist_and_checkpoint_reuse(self):
        calls, traces = [], []
        def biz(filters, query):
            calls.append('BIZ')
            query('get_business_metrics', filters)
            return {'status': 'SUCCEEDED', 'evidence': ['business']}
        def mq_bad(filters, query):
            calls.append('MQ')
            query('get_business_metrics', filters)
            return {'status': 'SUCCEEDED'}
        def query(tool, filters): return {'items': []}
        saver = InMemorySaver()
        graph = build_multi_graph(saver, query, {'BIZ': biz, 'MQ': mq_bad}, lambda k, d: traces.append((k, d)) or True)
        initial = {'graph_version': 1, 'filters': self.plan()}
        state = graph.invoke(initial, {'configurable': {'thread_id': 'first'}})
        self.assertEqual(state['result']['status'], 'PARTIAL')
        self.assertCountEqual(calls, ['BIZ', 'MQ'])
        self.assertEqual(len(traces), 4)
        self.assertNotIn('business', str(state['reports']['MQ']))
        def mq_ok(filters, query):
            calls.append('MQ-retry')
            query('get_event_trace', filters)
            return {'status': 'SUCCEEDED', 'evidence': ['queue']}
        retry = build_multi_graph(saver, query, {'BIZ': biz, 'MQ': mq_ok})
        initial['reports'] = {k: v for k, v in state['reports'].items() if v.get('status') == 'SUCCEEDED'}
        recovered = retry.invoke(initial, {'configurable': {'thread_id': 'second'}})
        self.assertEqual(recovered['result']['status'], 'SUCCEEDED')
        self.assertCountEqual(calls, ['BIZ', 'MQ', 'MQ-retry'])
        self.assertEqual(recovered['reports']['BIZ']['evidence'], ['business'])

    def test_budget_exhaustion_is_visible_in_partial_report(self):
        def handler(filters, query):
            query('get_business_metrics', filters)
            return {'status': 'SUCCEEDED'}
        def exhausted(tool, filters):
            raise BudgetExhausted('synthetic')
        graph = build_multi_graph(InMemorySaver(), exhausted, {'BIZ': handler, 'MQ': lambda f,q: {'status':'SUCCEEDED'}})
        result = graph.invoke({'graph_version':1, 'filters':self.plan()}, {'configurable':{'thread_id':'budget'}})['result']
        self.assertEqual('PARTIAL',result['status'])
        self.assertIn('Persistent query budget exhausted.',result['reports']['BIZ']['limitations'])

    def test_unselected_domain_never_invoked(self):
        def fail(*args): raise AssertionError('unselected handler called')
        handlers = {'BIZ': lambda f, q: {'status': 'SUCCEEDED'}, 'MQ': lambda f, q: {'status': 'SUCCEEDED'}, 'SYS': fail, 'ORDER': fail}
        graph = build_multi_graph(InMemorySaver(), lambda *_: {}, handlers)
        result = graph.invoke({'filters': self.plan()}, {'configurable': {'thread_id': 'x'}})
        self.assertEqual(result['result']['status'], 'SUCCEEDED')
        self.assertEqual(set(result['reports']), {'BIZ', 'MQ'})

    def test_independent_branches_run_concurrently(self):
        barrier = Barrier(2, timeout=3)
        def handler(f, q):
            barrier.wait()
            return {'status': 'SUCCEEDED', 'evidence': [{'source': 'test'}]}
        state = build_multi_graph(InMemorySaver(), lambda *_: {}, {'BIZ': handler, 'MQ': handler}).invoke(
            {'filters': self.plan()}, {'configurable': {'thread_id': 'parallel'}})
        self.assertEqual(state['result']['status'], 'SUCCEEDED')
        self.assertEqual({item['domain'] for item in state['result']['evidence']}, {'BIZ', 'MQ'})

    def test_direct_graph_enforces_domain_tool_whitelist(self):
        graph = build_graph(InMemorySaver(), lambda *_: {}, {'BIZ': lambda f, q: q('get_event_trace', {})})
        with self.assertRaises(ValueError):
            graph.invoke({'graph_version': 1, 'domain': 'BIZ', 'filters': {}}, {'configurable': {'thread_id': 'direct'}})


if __name__ == '__main__': unittest.main()
