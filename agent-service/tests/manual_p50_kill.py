"""Opt-in hard-kill drill for the actual Runtime worker against disposable PG."""
import json
import os
import subprocess
import sys
import time
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.parse import urlsplit

import httpx

from agent_runtime.config import Settings
from agent_runtime.store import Store
from agent_runtime.worker import run_one


def context(task):
    return {
        'taskId': task, 'status': 'QUEUED', 'domain': 'AUTO', 'grantId': 'synthetic-grant',
        'allowedTools': ['get_business_metrics'], 'version': 1,
        'expiresAt': '2099-01-01T00:00:00Z',
        'filters': {'domains': [{'domain': 'BIZ', 'filters': {}}, {'domain': 'SYS', 'filters': {}}]},
    }


def report(summary):
    return {'status': 'SUCCEEDED', 'summary': summary, 'evidence': [], 'metrics': {}, 'limitations': []}


def run_worker(store, settings, task, first):
    def upstream(request):
        return httpx.Response(200, json=context(task) if request.method == 'GET' else {'items': [], 'complete': True})

    def biz(filters, query):
        if not first:
            raise AssertionError('successful branch ran again')
        query('get_business_metrics', {})
        return report('persisted before process exit')

    def system(filters, query):
        if first:
            time.sleep(30)
        return report('recovered branch')

    return run_one(store, settings, 'first-worker' if first else 'successor',
                   {'BIZ': biz, 'SYS': system}, httpx.MockTransport(upstream))


def await_value(fn, maximum=12):
    deadline = time.monotonic() + maximum
    while time.monotonic() < deadline:
        value = fn()
        if value:
            return value
        time.sleep(.15)
    raise AssertionError('Timed out waiting for persisted state')


def main():
    dsn = os.environ['AGENT_P50_VERIFY_DSN']
    address = urlsplit(dsn)
    if os.getenv('AGENT_E2E_DISPOSABLE') != 'YES' or address.hostname not in ('127.0.0.1', 'localhost') or address.path != '/agent_p50_verify':
        raise RuntimeError('This drill requires the disposable loopback agent_p50_verify DB')
    settings = Settings(dsn, 'http://java.test', 'synthetic-java', 'synthetic-api', lease_seconds=7)
    store = Store(dsn)
    if len(sys.argv) == 3 and sys.argv[1] == '--worker':
        assert run_worker(store, settings, sys.argv[2], True)
        return
    store.migrate()
    task = '001-p50-kill-' + uuid.uuid4().hex
    event = {'eventId': uuid.uuid4().hex, 'eventType': 'agent.task.requested', 'version': 1,
             'aggregateId': task, 'occurredAt': datetime.now(timezone.utc).isoformat(),
             'payload': {'taskId': task, 'grantId': 'synthetic-grant'}}
    assert store.ingest(json.dumps(event).encode()) == 'accepted'

    def query(sql):
        with store.connect() as connection:
            return connection.execute(sql, (task,)).fetchone()

    process = subprocess.Popen([sys.executable, str(Path(__file__).resolve()), '--worker', task],
                               creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
    try:
        await_value(lambda: query("SELECT domain FROM agent_domain_results WHERE task_id=%s AND domain='BIZ' AND result->>'status'='SUCCEEDED'"))
        before = query('SELECT fence, worker_id, state FROM agent_jobs WHERE task_id=%s')
        assert before == {'fence': 1, 'worker_id': 'first-worker', 'state': 'RUNNING'}, before
        assert process.poll() is None
        process.kill()
        process.wait(timeout=6)
        assert process.returncode != 0
        await_value(lambda: query('SELECT task_id FROM agent_jobs WHERE task_id=%s AND lease_until<=now()'))
        assert run_worker(store, settings, task, False)
        after = query('SELECT fence, worker_id, state FROM agent_jobs WHERE task_id=%s')
        assert after == {'fence': 2, 'worker_id': 'successor', 'state': 'DONE'}, after
        completed = store.task(task)
        assert completed['status'] == 'SUCCEEDED'
        reports = completed['result']['reports']
        assert reports['BIZ']['summary'] == 'persisted before process exit'
        assert reports['SYS']['summary'] == 'recovered branch'
        charged = query('SELECT sum(used)::int AS used FROM agent_query_budget_versions WHERE task_id=%s')
        assert charged == {'used': 1}, charged
        evidence = {'status': 'PASS', 'taskId': task, 'firstWorkerExitCode': process.returncode,
                    'fenceBefore': before['fence'], 'fenceAfter': after['fence'],
                    'retainedBudgetCharges': charged['used'], 'reusedDomain': 'BIZ', 'rerunDomain': 'SYS'}
        if destination := os.getenv('AGENT_P50_VERIFY_EVIDENCE'):
            Path(destination).write_text(json.dumps(evidence, indent=2) + '\n', encoding='utf-8')
        print(json.dumps(evidence))
    finally:
        if process.poll() is None:
            process.kill()
            process.wait(timeout=6)


if __name__ == '__main__':
    main()
