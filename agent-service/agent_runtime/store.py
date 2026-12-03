import hashlib
import json
from datetime import datetime
from pathlib import Path
import psycopg
from psycopg.rows import dict_row
from psycopg.types.json import Jsonb

TYPES = {"agent.task.requested", "agent.signal.order_anomaly", "agent.signal.queue_anomaly", "agent.signal.system_anomaly", "agent.approval.decided", "agent.task.input", "agent.task.cancelled", "agent.task.authorization_changed"}
PAYLOAD_KEYS = {"taskId", "grantId", "caseKey", "signalVersion", "sourceEventId", "actionId", "kind"}


def validate_event(event):
    if not isinstance(event, dict) or set(event) != {"eventId", "eventType", "version", "aggregateId", "occurredAt", "payload"}:
        raise ValueError("invalid envelope")
    if type(event["version"]) is not int or event["version"] != 1 or event["eventType"] not in TYPES:
        raise ValueError("unknown version or event type")
    for key in ("eventId", "aggregateId", "occurredAt"):
        if not isinstance(event[key], str) or not event[key] or len(event[key]) > 256:
            raise ValueError("invalid " + key)
    dt = datetime.fromisoformat(event["occurredAt"].replace("Z", "+00:00"))
    if dt.tzinfo is None:
        raise ValueError("timestamp must include timezone")
    p = event["payload"]
    if not isinstance(p, dict) or not set(p) <= PAYLOAD_KEYS or not isinstance(p.get("taskId"), str) or not p["taskId"]:
        raise ValueError("invalid payload")
    if event['aggregateId'] != p['taskId']:
        raise ValueError('aggregate/task mismatch')
    required = {'taskId', 'grantId'}
    if event['eventType'].startswith('agent.signal.'):
        required |= {'caseKey', 'signalVersion', 'kind'}
    if event['eventType'] == 'agent.approval.decided':
        required.add('actionId')
    if not required <= set(p):
        raise ValueError('missing event fields')
    for k, v in p.items():
        if k == "signalVersion":
            if type(v) is not int or v < 1:
                raise ValueError("invalid signalVersion")
        elif not isinstance(v, str) or not v or len(v) > (64 if k == "kind" else 256):
            raise ValueError("invalid payload field")
    return event


class Store:
    def __init__(self, dsn):
        self.dsn = dsn

    def connect(self):
        return psycopg.connect(self.dsn, row_factory=dict_row)

    def migrate(self):
        with self.connect() as c:
            c.execute(Path(__file__).with_name("schema.sql").read_text(encoding="utf-8"))

    def ingest(self, raw):
        digest = hashlib.sha256(raw).hexdigest()
        try:
            event = validate_event(json.loads(raw))
        except (ValueError, TypeError, UnicodeDecodeError, KeyError):
            with self.connect() as c:
                c.execute("INSERT INTO agent_quarantine(reason,digest) VALUES (%s,%s)", ("invalid_event", digest))
            return "quarantined"
        # Canonical digest treats JSON whitespace/property order as equivalent content.
        digest = hashlib.sha256(json.dumps(event, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()).hexdigest()
        task = event["payload"]["taskId"]
        with self.connect() as c:
            inserted = c.execute("INSERT INTO agent_inbox(event_id,digest,task_id) VALUES (%s,%s,%s) ON CONFLICT DO NOTHING RETURNING event_id", (event["eventId"], digest, task)).fetchone()
            if not inserted:
                old = c.execute("SELECT digest FROM agent_inbox WHERE event_id=%s", (event["eventId"],)).fetchone()
                if old["digest"] != digest:
                    c.execute("INSERT INTO agent_quarantine(reason,digest) VALUES (%s,%s)", ("event_id_conflict", digest))
                    return "quarantined"
                return "duplicate"
            c.execute("INSERT INTO agent_tasks(task_id,status) VALUES (%s,'QUEUED') ON CONFLICT DO NOTHING", (task,))
            if event['eventType'] == 'agent.approval.decided':
                c.execute("INSERT INTO agent_task_events(task_id,kind,details) VALUES (%s,%s,%s)", (task, 'APPROVAL_DECIDED', Jsonb({'actionId': event['payload']['actionId']})))
                return 'accepted'
            c.execute("INSERT INTO agent_jobs(task_id) VALUES (%s) ON CONFLICT(task_id) DO UPDATE SET wake_seq=agent_jobs.wake_seq+1, available_at=now(), attempts=CASE WHEN agent_jobs.state='RUNNING' THEN agent_jobs.attempts ELSE 0 END, state=CASE WHEN agent_jobs.state='RUNNING' THEN 'RUNNING' ELSE 'READY' END", (task,))
            c.execute("INSERT INTO agent_task_events(task_id,kind) VALUES (%s,%s)", (task, "WAKE_RECEIVED"))
        return "accepted"

    def claim(self, worker, lease, max_active=2):
        if type(max_active) is not int or not 1 <= max_active <= 32:
            raise ValueError('invalid worker admission limit')
        with self.connect() as c:
            # One transaction-wide lock serializes count + claim across processes.
            c.execute("SELECT pg_advisory_xact_lock(576382109435103)")
            c.execute("INSERT INTO agent_worker_limits(id,max_active) VALUES (1,%s) ON CONFLICT DO NOTHING", (max_active,))
            configured = c.execute("SELECT max_active FROM agent_worker_limits WHERE id=1").fetchone()['max_active']
            if configured != max_active:
                raise RuntimeError('worker admission configuration mismatch')
            active = c.execute("SELECT count(*) AS n FROM agent_jobs WHERE state='RUNNING' AND lease_until>now()").fetchone()['n']
            if active >= configured:
                return None
            row = c.execute("""SELECT task_id FROM agent_jobs WHERE (state='READY' AND available_at <= now()) OR (state='RUNNING' AND lease_until < now()) ORDER BY task_id FOR UPDATE SKIP LOCKED LIMIT 1""").fetchone()
            if not row:
                return None
            job = c.execute("""UPDATE agent_jobs SET state='RUNNING', worker_id=%s, fence=fence+1, claimed_seq=wake_seq, lease_until=now()+(%s * interval '1 second'), attempts=attempts+1 WHERE task_id=%s RETURNING *""", (worker, lease, row['task_id'])).fetchone()
            c.execute("UPDATE agent_tasks SET status='RUNNING',updated_at=now() WHERE task_id=%s", (row['task_id'],))
            c.execute("INSERT INTO agent_task_events(task_id,kind) VALUES (%s,'STARTED')", (row['task_id'],))
            return job

    def finish(self, job, status, result):
        with self.connect() as c:
            current = c.execute("SELECT * FROM agent_jobs WHERE task_id=%s FOR UPDATE", (job['task_id'],)).fetchone()
            if not current or current['worker_id'] != job['worker_id'] or current['fence'] != job['fence'] or current['state'] != 'RUNNING':
                return False
            valid = c.execute("SELECT lease_until > now() AS valid FROM agent_jobs WHERE task_id=%s", (job['task_id'],)).fetchone()['valid']
            if not valid:
                return False
            pending = current['wake_seq'] > current['claimed_seq']
            retry = status == 'RETRY_WAIT' and current['attempts'] < 3
            c.execute("UPDATE agent_jobs SET state=%s,lease_until=NULL,available_at=now()+(%s * interval '1 second') WHERE task_id=%s", ('READY' if pending or retry else 'DONE', 0 if pending or not retry else 2 ** current['attempts'], job['task_id']))
            c.execute("UPDATE agent_tasks SET status=%s,result=%s,updated_at=now() WHERE task_id=%s", ('QUEUED' if pending else status, Jsonb(result), job['task_id']))
            c.execute("INSERT INTO agent_task_events(task_id,kind,details) VALUES (%s,%s,%s)", (job['task_id'], status, Jsonb({"fence": job['fence']})))
            return True

    def trace(self, job, kind, details):
        with self.connect() as c:
            result = c.execute("""INSERT INTO agent_task_events(task_id,kind,details) SELECT task_id,%s,%s FROM agent_jobs WHERE task_id=%s AND state='RUNNING' AND worker_id=%s AND fence=%s AND lease_until>now() RETURNING id""", (kind, Jsonb(details), job['task_id'], job['worker_id'], job['fence'])).fetchone()
            return bool(result)

    def spend_query(self, job, context_version, limit):
        """Charge before the call, across retries and workers; stale leases cannot spend."""
        if type(context_version) is not int or context_version < 1 or type(limit) is not int or not 1 <= limit <= 30:
            raise ValueError('invalid query budget')
        with self.connect() as c:
            owner = c.execute("SELECT task_id FROM agent_jobs WHERE task_id=%s AND state='RUNNING' AND worker_id=%s AND fence=%s AND lease_until>now() FOR UPDATE", (job['task_id'], job['worker_id'], job['fence'])).fetchone()
            if not owner:
                return 'LEASE_LOST'
            c.execute("INSERT INTO agent_query_budget_versions(task_id,context_version,max_queries) VALUES (%s,%s,%s) ON CONFLICT DO NOTHING", (job['task_id'], context_version, limit))
            charged = c.execute("UPDATE agent_query_budget_versions SET used=used+1 WHERE task_id=%s AND context_version=%s AND used<max_queries RETURNING used", (job['task_id'], context_version)).fetchone()
            return 'CHARGED' if charged else 'EXHAUSTED'

    def spend_model(self, job, context_version):
        """Charge each outbound request before sending, even across worker restarts."""
        if type(context_version) is not int or context_version < 1:
            raise ValueError('invalid model budget context')
        with self.connect() as c:
            owner = c.execute("SELECT task_id FROM agent_jobs WHERE task_id=%s AND state='RUNNING' AND worker_id=%s AND fence=%s AND lease_until>now() FOR UPDATE", (job['task_id'], job['worker_id'], job['fence'])).fetchone()
            if not owner:
                return 'LEASE_LOST'
            charge = c.execute("""INSERT INTO agent_model_budget_versions(task_id,context_version,used) VALUES (%s,%s,1)
                ON CONFLICT(task_id,context_version) DO UPDATE SET used=agent_model_budget_versions.used+1
                WHERE agent_model_budget_versions.used<2 RETURNING used""", (job['task_id'], context_version)).fetchone()
            return 'CHARGED' if charge else 'EXHAUSTED'

    def spend_model_follow_up(self, job, context_version):
        """One model-guided read per authorization version, including across worker replacement."""
        with self.connect() as c:
            owner = c.execute("SELECT task_id FROM agent_jobs WHERE task_id=%s AND state='RUNNING' AND worker_id=%s AND fence=%s AND lease_until>now() FOR UPDATE", (job['task_id'], job['worker_id'], job['fence'])).fetchone()
            if not owner:
                return 'LEASE_LOST'
            claimed = c.execute("""UPDATE agent_model_budget_versions SET follow_up_used=true
                WHERE task_id=%s AND context_version=%s AND NOT follow_up_used RETURNING used""",
                (job['task_id'], context_version)).fetchone()
            return 'CHARGED' if claimed else 'EXHAUSTED'

    def execution_summary(self, task_id):
        with self.connect() as c:
            summary = c.execute("""SELECT
                count(*) FILTER (WHERE kind='TOOL_STARTED') AS tool_calls,
                count(DISTINCT details->>'tool') FILTER (WHERE kind='TOOL_STARTED') AS distinct_tools,
                count(*) FILTER (WHERE kind='TOOL_STARTED' AND details->>'phase'='FOLLOW_UP') AS follow_up_calls,
                count(*) FILTER (WHERE kind='TOOL_FINISHED' AND details->>'outcome'='SUCCEEDED') AS tool_succeeded,
                count(*) FILTER (WHERE kind='TOOL_FINISHED' AND details->>'outcome'='PARTIAL') AS tool_partial,
                count(*) FILTER (WHERE kind='TOOL_FINISHED' AND details->>'outcome'='FAILED') AS tool_failed,
                count(*) FILTER (WHERE kind='TOOL_SKIPPED') AS tool_skipped,
                count(*) FILTER (WHERE kind='MODEL_STARTED') AS model_calls,
                count(*) FILTER (WHERE kind='MODEL_FINISHED' AND details->>'outcome'='SUCCEEDED') AS model_succeeded,
                count(*) FILTER (WHERE kind='MODEL_FINISHED' AND details->>'outcome'='FAILED') AS model_failed
                FROM agent_task_events WHERE task_id=%s
                AND kind IN ('TOOL_STARTED','TOOL_FINISHED','TOOL_SKIPPED','MODEL_STARTED','MODEL_FINISHED')""", (task_id,)).fetchone()
        summary['tool_unfinished'] = max(0, summary['tool_calls'] - summary['tool_succeeded'] - summary['tool_partial'] - summary['tool_failed'])
        summary['model_unfinished'] = max(0, summary['model_calls'] - summary['model_succeeded'] - summary['model_failed'])
        return summary

    def save_branch(self, job, context_hash, domain, report):
        with self.connect() as c:
            current = c.execute("SELECT state,worker_id,fence,lease_until > now() AS valid FROM agent_jobs WHERE task_id=%s FOR UPDATE", (job['task_id'],)).fetchone()
            if not current or current['state'] != 'RUNNING' or current['worker_id'] != job['worker_id'] or current['fence'] != job['fence'] or not current['valid']:
                return False
            c.execute("""INSERT INTO agent_domain_results(task_id,context_hash,domain,result) VALUES (%s,%s,%s,%s)
                ON CONFLICT(task_id,context_hash,domain) DO UPDATE SET result=EXCLUDED.result""", (job['task_id'], context_hash, domain, Jsonb(report)))
            return True

    def branches(self, task_id, context_hash):
        with self.connect() as c:
            rows = c.execute("SELECT domain,result FROM agent_domain_results WHERE task_id=%s AND context_hash=%s", (task_id, context_hash)).fetchall()
            return {r['domain']: r['result'] for r in rows if r['result'].get('status') == 'SUCCEEDED'}

    def health(self):
        with self.connect() as c:
            jobs = c.execute("SELECT state,count(*) AS n FROM agent_jobs GROUP BY state").fetchall()
            actions = c.execute("SELECT state,count(*) AS n FROM agent_action_jobs GROUP BY state").fetchall()
            quarantined = c.execute("SELECT count(*) AS n FROM agent_quarantine").fetchone()['n']
            return {'available': True, 'jobs': {r['state']: r['n'] for r in jobs},
                    'actions': {r['state']: r['n'] for r in actions}, 'quarantined': quarantined}

    def task(self, task_id):
        with self.connect() as c:
            return c.execute("SELECT * FROM agent_tasks WHERE task_id=%s", (task_id,)).fetchone()

    def events(self, task_id, after=0, limit=50):
        with self.connect() as c:
            return c.execute("SELECT id,kind,details,created_at FROM agent_task_events WHERE task_id=%s AND id>%s ORDER BY id LIMIT %s", (task_id, after, limit)).fetchall()
