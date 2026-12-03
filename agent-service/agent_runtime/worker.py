import hashlib
import json
import time
import uuid
from datetime import datetime, timezone
import httpx
import psycopg
from langgraph.checkpoint.postgres import PostgresSaver
from .client import JavaClient
from .graph import build_graph, build_multi_graph, GRAPH_VERSION, TOOLS, BudgetExhausted
from .store import Store
from .router import route
from .model_assist import configured_assistant


def validate_expiry(value):
    if not isinstance(value, str):
        raise ValueError('missing grant expiry')
    expiry = datetime.fromisoformat(value.replace('Z', '+00:00'))
    if expiry.tzinfo is None or expiry <= datetime.now(timezone.utc):
        raise ValueError('expired or invalid grant')


def run_one(store, settings, worker_id, handlers=None, transport=None, model=None, assistant=None):
    job = store.claim(worker_id, settings.lease_seconds, settings.max_active)
    if not job:
        return False
    task_id = job['task_id']
    deadline = time.monotonic() + max(0, settings.lease_seconds - 1)
    client = JavaClient(settings.java_base, settings.java_token, min(settings.max_queries, 30), transport)
    try:
        if store.task(task_id)['graph_version'] != GRAPH_VERSION:
            raise ValueError('incompatible persisted graph version')
        ctx = client.context(task_id)
        if ctx.get('taskId') != task_id:
            raise ValueError('task context mismatch')
        status = ctx.get('status')
        if status in ('CANCELLED', 'SUCCEEDED', 'FAILED', 'NEEDS_MANUAL'):
            store.finish(job, status, {})
            return True
        if status not in ('QUEUED', 'RUNNING', 'WAITING_INPUT', 'WAITING_APPROVAL', 'RETRY_WAIT'):
            raise ValueError('invalid task status')
        if status in ('WAITING_INPUT', 'WAITING_APPROVAL'):
            store.finish(job, status, {})
            return True
        domain, grant = ctx.get('domain'), ctx.get('grantId')
        allowed = ctx.get('allowedTools')
        if not isinstance(grant, str) or not grant or not isinstance(allowed, list) or not all(isinstance(x, str) for x in allowed) or type(ctx.get('version')) is not int:
            raise ValueError('missing authoritative authorization')
        validate_expiry(ctx.get('expiresAt'))
        filters = ctx.get('filters')
        chosen = route(domain, filters, model)
        if chosen == 'MULTI':
            client.max_queries = 30
        if not store.trace(job, 'ROUTED', {'requestedDomain': domain, 'domain': chosen, 'fence': job['fence']}):
            return True
        if chosen is None:
            store.finish(job, 'WAITING_INPUT', {'reason': 'domain is ambiguous; provide a domain and valid filters'})
            return True
        def audit(kind, details):
            return store.trace(job, kind, {**details, 'contextVersion': ctx['version'], 'fence': job['fence']})

        def query(tool_id, filters, phase='BASELINE'):
            details = {'tool': tool_id, 'phase': phase,
                       'domain': next((name for name, tools in TOOLS.items() if tool_id in tools), 'UNKNOWN')}
            if time.monotonic() >= deadline:
                audit('TOOL_SKIPPED', {**details, 'reason': 'DEADLINE'})
                raise TimeoutError('read-only lease deadline reached')
            try:
                validate_expiry(ctx.get('expiresAt'))
                if tool_id not in allowed or not isinstance(filters, dict):
                    raise ValueError('tool not authorized')
            except ValueError:
                audit('TOOL_SKIPPED', {**details, 'reason': 'UNAUTHORIZED'})
                raise
            budget = store.spend_query(job, ctx['version'], min(settings.max_queries, 12) if chosen != 'MULTI' else 30)
            if budget == 'EXHAUSTED':
                audit('QUERY_BUDGET_EXHAUSTED', {})
                audit('TOOL_SKIPPED', {**details, 'reason': 'BUDGET'})
                raise BudgetExhausted('persistent query budget exhausted')
            if budget != 'CHARGED':
                raise RuntimeError('lease lost before query')
            details = {**details, 'attemptId': str(uuid.uuid4()), 'filterKeys': sorted(filters)}
            if not audit('TOOL_STARTED', details):
                raise RuntimeError('lease lost before tool call')
            began = time.monotonic()
            try:
                response = client.query(task_id, grant, tool_id, filters)
            except Exception as exc:
                reason = 'TIMEOUT' if isinstance(exc, httpx.TimeoutException) else 'JAVA_UNAVAILABLE' if isinstance(exc, httpx.NetworkError) else 'QUERY_FAILED'
                outcome = {**details, 'outcome': 'FAILED', 'reason': reason,
                           'elapsedMs': round((time.monotonic() - began) * 1000)}
                if isinstance(exc, httpx.HTTPStatusError):
                    outcome['httpStatus'] = exc.response.status_code
                audit('TOOL_FINISHED', outcome)
                raise
            valid = isinstance(response, dict) and isinstance(response.get('items'), list) and type(response.get('complete')) is bool
            outcome = {**details, 'outcome': 'SUCCEEDED' if valid and response['complete'] else 'PARTIAL' if valid else 'FAILED',
                       'elapsedMs': round((time.monotonic() - began) * 1000)}
            if valid:
                outcome['itemCount'] = len(response['items'])
            else:
                outcome['reason'] = 'INVALID_TOOL_RESPONSE'
            audit('TOOL_FINISHED', outcome)
            return response

        # A lease generation owns its own checkpoint thread; stale workers cannot
        # overwrite a successor's graph state. Every retry rechecks authorization.
        with psycopg.connect(settings.pg_dsn, autocommit=True, prepare_threshold=0) as conn:
            saver = PostgresSaver(conn)
            saver.setup()
            fingerprint = hashlib.sha256(json.dumps([grant, sorted(allowed)], separators=(',', ':')).encode()).hexdigest()
            initial = {'graph_version': GRAPH_VERSION, 'context_version': ctx['version'], 'authorization_fingerprint': fingerprint, 'domain': chosen, 'filters': filters}
            context_hash = hashlib.sha256(json.dumps(initial, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
            graph = (build_multi_graph(saver, query, handlers, lambda kind, details: store.trace(job, kind, {**details, 'fence': job['fence']}),
                                       lambda branch, report: store.save_branch(job, context_hash, branch, report))
                     if chosen == 'MULTI' else build_graph(saver, query, handlers))
            previous = graph.get_state({'configurable': {'thread_id': f'{task_id}:{job["fence"] - 1}'}}) if job['fence'] > 1 else None
            old = previous.values if previous else {}
            matching = all(old.get(k) == v for k, v in initial.items())
            if chosen == 'MULTI':
                initial['reports'] = store.branches(task_id, context_hash)
                state = graph.invoke(initial, {'configurable': {'thread_id': f'{task_id}:{job["fence"]}'}})
            elif (previous and not previous.next and 'result' in old and matching):
                graph.update_state({'configurable': {'thread_id': f'{task_id}:{job["fence"]}'}}, old, as_node='analyze')
                state = old
            else:
                state = graph.invoke(initial, {'configurable': {'thread_id': f'{task_id}:{job["fence"]}'}})
        result = state['result']
        # A control update may arrive after the last query but before persistence.
        def context_changed():
            current = client.context(task_id)
            return (current.get('version') != ctx['version'] or current.get('grantId') != grant or
                    current.get('status') in ('CANCELLED', 'SUCCEEDED', 'FAILED', 'NEEDS_MANUAL'))

        if context_changed():
            store.finish(job, 'RETRY_WAIT', {'reason': 'authoritative context changed'})
            return True
        if assistant is not None:
            def charge_model():
                validate_expiry(ctx.get('expiresAt'))
                return store.spend_model(job, ctx['version'])

            try:
                assist = assistant.enhance(
                    chosen, result, filters, allowed,
                    lambda tool, params: query(tool, params, 'FOLLOW_UP'),
                    charge_model, deadline - 7, audit=audit,
                    claim_follow_up=lambda: store.spend_model_follow_up(job, ctx['version']),
                )
            except Exception:
                assist = {'status': 'DEGRADED', 'reason': 'ASSIST_UNAVAILABLE', 'calls': 0}
            if (assist.get('calls') or assist.get('followUp')) and context_changed():
                store.finish(job, 'RETRY_WAIT', {'reason': 'authoritative context changed'})
                return True
            result = {**result, 'modelAssist': assist}
            store.trace(job, 'MODEL_ASSIST', {key: assist[key] for key in ('status', 'reason', 'calls') if key in assist})
        # Register only the deterministic single-event MQ suggestion; an explicit
        # owner submission and a separate ADMIN decision are still mandatory.
        filters = ctx.get('filters', {})
        mq = filters if domain == 'MQ' else next((b.get('filters') for b in filters.get('domains', []) if isinstance(b, dict) and b.get('domain') == 'MQ'), {}) if domain == 'AUTO' and isinstance(filters, dict) else {}
        if isinstance(mq, dict) and set(mq) == {'eventId'} and isinstance(mq['eventId'], str):
            reports = result.get('reports') if isinstance(result.get('reports'), dict) else {'MQ': result} if chosen == 'MQ' else {}
            report = reports.get('MQ', {})
            for suggestion in report.get('suggestions', []) if isinstance(report, dict) else []:
                if (isinstance(suggestion, dict) and suggestion.get('action') == 'OUTBOX_REPLAY' and
                    suggestion.get('eventId') == mq['eventId'] and isinstance(suggestion.get('previewFingerprint'), str)):
                    try:
                        draft = client.register_replay_draft(task_id, grant, mq['eventId'], suggestion['previewFingerprint'])
                        store.trace(job, 'ACTION_DRAFT', {'actionId': draft.get('actionId'), 'status': draft.get('status')})
                    except (httpx.HTTPError, ValueError, KeyError) as exc:
                        code = exc.response.status_code if isinstance(exc, httpx.HTTPStatusError) else None
                        store.trace(job, 'ACTION_DRAFT_UNAVAILABLE', {'httpStatus': code})
        result_status = result.get('status', 'SUCCEEDED')
        result_status = {'complete': 'SUCCEEDED', 'incomplete': 'PARTIAL'}.get(result_status, result_status)
        if result_status not in ('SUCCEEDED', 'PARTIAL', 'NEEDS_MANUAL', 'WAITING_INPUT'):
            result_status = 'PARTIAL'
        if not store.trace(job, 'DOMAIN_COMPLETED', {'domain': chosen, 'status': result_status, 'fence': job['fence']}):
            return True
        store.finish(job, result_status, result)
    except BudgetExhausted:
        store.finish(job, 'NEEDS_MANUAL', {'reason': 'persistent query budget exhausted'})
    except (httpx.TimeoutException, httpx.NetworkError, httpx.HTTPStatusError) as exc:
        retryable = not isinstance(exc, httpx.HTTPStatusError) or exc.response.status_code in (429, 502, 503, 504)
        store.finish(job, 'RETRY_WAIT' if retryable and job['attempts'] < 3 else 'NEEDS_MANUAL', {'reason': 'upstream unavailable' if retryable else 'upstream rejected request'})
    except Exception:
        store.finish(job, 'NEEDS_MANUAL', {'reason': 'runtime or contract error'})
    finally:
        client.client.close()
    return True


def main():
    from .config import Settings
    settings = Settings.from_env()
    store = Store(settings.pg_dsn)
    store.migrate()
    identity = str(uuid.uuid4())
    assistant = configured_assistant()
    while True:
        if not run_one(store, settings, identity, assistant=assistant):
            time.sleep(1)


if __name__ == '__main__':
    main()
