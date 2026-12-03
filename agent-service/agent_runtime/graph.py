from importlib import import_module
from typing import TypedDict, Annotated
from langgraph.graph import StateGraph, START, END

class BudgetExhausted(RuntimeError):
    pass


GRAPH_VERSION = 1
DOMAINS = {"BIZ": "agent_domains.biz", "ORDER": "agent_domains.order", "SYS": "agent_domains.sys", "MQ": "agent_domains.mq"}
TOOLS = {"BIZ": {"get_business_metrics"}, "ORDER": {"get_order_diagnostics"}, "SYS": {"get_system_snapshot"}, "MQ": {"list_reliability_issues", "get_event_trace", "get_queue_metrics", "preview_outbox_replay"}}


def validate_plan(filters):
    if not isinstance(filters, dict) or set(filters) != {'domains'} or not isinstance(filters['domains'], list) or not 2 <= len(filters['domains']) <= 3:
        raise ValueError('invalid multi-domain plan')
    seen = set()
    for entry in filters['domains']:
        if not isinstance(entry, dict) or set(entry) != {'domain', 'filters'} or entry['domain'] not in DOMAINS or entry['domain'] in seen or not isinstance(entry['filters'], dict):
            raise ValueError('invalid multi-domain entry')
        seen.add(entry['domain'])
    return filters['domains']


def merge_reports(left, right):
    return {**left, **right}


class State(TypedDict, total=False):
    graph_version: int
    domain: str
    filters: dict
    context_version: int
    authorization_fingerprint: str
    result: dict
    reports: Annotated[dict, merge_reports]


def resolve(domain):
    module_name = DOMAINS.get(domain)
    if not module_name:
        raise ValueError("unsupported or ambiguous domain")
    try:
        module = import_module(module_name)
    except ModuleNotFoundError as exc:
        if exc.name not in (module_name, "agent_domains"):
            raise
        return lambda filters, query: {"status": "PARTIAL", "reason": "domain handler unavailable", "evidence": []}
    return module.analyze


def scoped_query(domain, query):
    def scoped(tool, filters):
        if tool not in TOOLS.get(domain, set()):
            raise ValueError('tool outside domain whitelist')
        return query(tool, filters)
    return scoped


def normalize_report(report):
    if not isinstance(report, dict):
        raise ValueError('domain result must be an object')
    report = dict(report)
    report['status'] = {'complete': 'SUCCEEDED', 'incomplete': 'PARTIAL'}.get(report.get('status'), report.get('status', 'PARTIAL'))
    return report


def build_graph(checkpointer, query, handlers=None):
    def analyze(state):
        if state.get("graph_version") != GRAPH_VERSION:
            raise ValueError("incompatible graph version")
        handler = (handlers or {}).get(state["domain"]) or resolve(state["domain"])
        result = normalize_report(handler(state.get("filters", {}), scoped_query(state['domain'], query)))
        return {"result": result}
    graph = StateGraph(State)
    graph.add_node("analyze", analyze)
    graph.add_edge(START, "analyze")
    graph.add_edge("analyze", END)
    return graph.compile(checkpointer=checkpointer)


def build_multi_graph(checkpointer, query, handlers=None, trace=None, persist=None):
    """Checkpoint after each explicit branch; handler failures are partial evidence."""
    def node(domain):
        def run(state):
            entries = validate_plan(state['filters'])
            entry = next((x for x in entries if x['domain'] == domain), None)
            reports = dict(state.get('reports') or {})
            if entry is None or reports.get(domain, {}).get('status') == 'SUCCEEDED':
                return {}
            if trace and not trace('DOMAIN_STARTED', {'domain': domain}):
                raise RuntimeError('lease lost')
            try:
                report = normalize_report(((handlers or {}).get(domain) or resolve(domain))(entry['filters'], scoped_query(domain, query)))
            except BudgetExhausted:
                report = {'status': 'PARTIAL', 'evidence': [], 'limitations': ['Persistent query budget exhausted.']}
            except Exception:
                report = {'status': 'PARTIAL', 'evidence': [], 'limitations': ['Domain analysis could not be completed.']}
            if persist and not persist(domain, report):
                raise RuntimeError('lease lost')
            if trace and not trace('DOMAIN_COMPLETED', {'domain': domain, 'status': report.get('status', 'PARTIAL')}):
                raise RuntimeError('lease lost')
            return {'reports': {domain: report}}
        return run
    def aggregate(state):
        reports = state.get('reports', {})
        complete = all(reports.get(x['domain'], {}).get('status') == 'SUCCEEDED' for x in validate_plan(state['filters']))
        evidence, limitations, metrics = [], [], {}
        for domain, report in reports.items():
            for item in report.get('evidence', []) if isinstance(report.get('evidence'), list) else []:
                evidence.append({'domain': domain, 'detail': item})
            for item in report.get('limitations', []) if isinstance(report.get('limitations'), list) else []:
                if isinstance(item, str): limitations.append(f'{domain}: {item}')
            if isinstance(report.get('metrics'), dict): metrics[domain] = report['metrics']
        if not complete: limitations.append('At least one domain is incomplete; conclusions are limited to available evidence.')
        return {'result': {'status': 'SUCCEEDED' if complete else 'PARTIAL', 'summary': 'Explicit cross-domain read-only analysis.', 'reports': reports,
                           'evidence': evidence, 'metrics': metrics, 'limitations': limitations}}
    graph = StateGraph(State)
    for domain in DOMAINS:
        graph.add_node(domain, node(domain))
        graph.add_edge(START, domain)
    graph.add_node('aggregate', aggregate)
    graph.add_edge(list(DOMAINS), 'aggregate')
    graph.add_edge('aggregate', END)
    return graph.compile(checkpointer=checkpointer)
