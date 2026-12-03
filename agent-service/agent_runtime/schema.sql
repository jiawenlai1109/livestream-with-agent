CREATE TABLE IF NOT EXISTS agent_tasks (task_id text PRIMARY KEY, status text NOT NULL, graph_version integer NOT NULL DEFAULT 1, result jsonb, updated_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE IF NOT EXISTS agent_jobs (task_id text PRIMARY KEY REFERENCES agent_tasks(task_id), state text NOT NULL DEFAULT 'READY', fence bigint NOT NULL DEFAULT 0, lease_until timestamptz, worker_id text, wake_seq bigint NOT NULL DEFAULT 1, claimed_seq bigint NOT NULL DEFAULT 0, attempts integer NOT NULL DEFAULT 0);
ALTER TABLE agent_jobs ADD COLUMN IF NOT EXISTS available_at timestamptz NOT NULL DEFAULT now();
CREATE TABLE IF NOT EXISTS agent_inbox (event_id text PRIMARY KEY, digest text NOT NULL, task_id text NOT NULL, received_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE IF NOT EXISTS agent_quarantine (id bigserial PRIMARY KEY, reason text NOT NULL, digest text NOT NULL, received_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE IF NOT EXISTS agent_task_events (id bigserial PRIMARY KEY, task_id text NOT NULL, kind text NOT NULL, details jsonb NOT NULL DEFAULT '{}', created_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX IF NOT EXISTS agent_jobs_ready_idx ON agent_jobs(state, lease_until);
CREATE INDEX IF NOT EXISTS agent_task_events_task_idx ON agent_task_events(task_id, id);
CREATE TABLE IF NOT EXISTS agent_domain_results (task_id text NOT NULL REFERENCES agent_tasks(task_id), context_hash text NOT NULL, domain text NOT NULL, result jsonb NOT NULL, PRIMARY KEY(task_id, context_hash, domain));
CREATE TABLE IF NOT EXISTS agent_action_jobs (
 action_id text PRIMARY KEY, state text NOT NULL DEFAULT 'READY', fence bigint NOT NULL DEFAULT 0,
 lease_until timestamptz, worker_id text, next_attempt_at timestamptz NOT NULL DEFAULT now(),
 attempts integer NOT NULL DEFAULT 0, receipt text, verification text NOT NULL DEFAULT 'UNKNOWN', updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS agent_action_jobs_ready_idx ON agent_action_jobs(state, next_attempt_at, lease_until);

-- Versioned authorization budgets persist across process restarts and retries.
CREATE TABLE IF NOT EXISTS agent_query_budget_versions (task_id text NOT NULL REFERENCES agent_tasks(task_id), context_version bigint NOT NULL, used integer NOT NULL DEFAULT 0, max_queries integer NOT NULL, PRIMARY KEY(task_id,context_version), CHECK (context_version>0 AND used>=0 AND used<=max_queries));

CREATE TABLE IF NOT EXISTS agent_worker_limits (id integer PRIMARY KEY CHECK (id=1), max_active integer NOT NULL CHECK (max_active BETWEEN 1 AND 32));

CREATE TABLE IF NOT EXISTS agent_model_budget_versions (
  task_id text NOT NULL REFERENCES agent_tasks(task_id),
  context_version bigint NOT NULL CHECK (context_version > 0),
  used integer NOT NULL CHECK (used BETWEEN 1 AND 2),
  PRIMARY KEY(task_id,context_version)
);
ALTER TABLE agent_model_budget_versions ADD COLUMN IF NOT EXISTS follow_up_used boolean NOT NULL DEFAULT false;
