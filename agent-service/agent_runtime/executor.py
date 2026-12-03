"""Dedicated executor process: only fixed Java action endpoints, never exposed as model tools."""
import os
import time
import uuid
from urllib.parse import urlsplit
import httpx
from .store import Store


def origin(value):
    p = urlsplit(value)
    if p.scheme not in ('http', 'https') or not p.hostname or p.username or p.password or p.query or p.fragment or p.path not in ('', '/'):
        raise ValueError('invalid Java origin')
    return value.rstrip('/')


def step(store, client, worker):
    # Java is authoritative. Polling makes notification loss recoverable.
    response = client.get('/internal/agent/v1/actions')
    response.raise_for_status()
    ids = response.json()['items']
    if not isinstance(ids, list) or len(ids) > 20:
        raise ValueError('invalid ready response')
    with store.connect() as c:
        for action_id in ids:
            parsed = str(uuid.UUID(action_id))
            if parsed != action_id:
                raise ValueError('invalid action ID')
            c.execute("INSERT INTO agent_action_jobs(action_id) VALUES (%s) ON CONFLICT DO NOTHING", (parsed,))
        job = c.execute("""WITH candidate AS (
          SELECT action_id FROM agent_action_jobs WHERE (state IN ('READY','UNKNOWN','QUEUED') OR (state='RUNNING' AND lease_until<now()))
          AND next_attempt_at<=now() ORDER BY updated_at FOR UPDATE SKIP LOCKED LIMIT 1)
          UPDATE agent_action_jobs j SET state='RUNNING',worker_id=%s,fence=fence+1,lease_until=now()+interval '30 seconds',attempts=attempts+1,updated_at=now()
          FROM candidate WHERE j.action_id=candidate.action_id RETURNING j.*""", (worker,)).fetchone()
    if not job:
        return False
    state, receipt, verification = 'UNKNOWN', None, 'UNKNOWN'
    try:
        path = '/internal/agent/v1/actions/' + job['action_id']
        current = client.get(path)
        current.raise_for_status()
        data = current.json()
        if data.get('actionId') != job['action_id']:
            raise ValueError('action mismatch')
        if data.get('status') == 'APPROVED' and not data.get('receipt'):
            result = client.post(path + '/execute')
            if result.status_code in (403, 404, 409):
                state = 'NEEDS_MANUAL'
            else:
                result.raise_for_status()
                data = result.json()
        if state != 'NEEDS_MANUAL':
            receipt_data, verification = data.get('receipt'), data.get('verification', 'UNKNOWN')
            receipt = receipt_data.get('result') if isinstance(receipt_data, dict) else None
            if receipt == 'QUEUED':
                state = 'VERIFIED' if verification == 'VERIFIED' else 'QUEUED'
            elif data.get('status') != 'APPROVED':
                state = 'NEEDS_MANUAL'
    except (httpx.HTTPError, ValueError, KeyError):
        # Never infer success from a timeout; query authoritative receipt next time.
        state = 'UNKNOWN'
    if state in ('UNKNOWN', 'QUEUED') and job['attempts'] >= 180:
        state = 'NEEDS_MANUAL'
    with store.connect() as c:
        c.execute("""UPDATE agent_action_jobs SET state=%s,receipt=%s,verification=%s,lease_until=NULL,
          next_attempt_at=now()+interval '10 seconds',updated_at=now() WHERE action_id=%s AND worker_id=%s AND fence=%s AND lease_until>now()""",
          (state, receipt, verification, job['action_id'], worker, job['fence']))
    return True


def main():
    dsn, base, token = (os.getenv(k, '') for k in ('AGENT_PG_DSN', 'AGENT_JAVA_BASE', 'AGENT_EXECUTOR_JAVA_TOKEN'))
    runtime = os.getenv('AGENT_RUNTIME_JAVA_TOKEN', '')
    if not dsn or not token or (runtime and token == runtime):
        raise RuntimeError('executor requires its own distinct credential')
    store = Store(dsn)
    store.migrate()
    worker = str(uuid.uuid4())
    with httpx.Client(base_url=origin(base), headers={'Authorization': 'Bearer ' + token}, timeout=5, follow_redirects=False) as client:
        while True:
            try:
                if not step(store, client, worker):
                    time.sleep(2)
            except (httpx.HTTPError, ValueError, KeyError):
                time.sleep(5)


if __name__ == '__main__':
    main()
