CREATE TABLE agent_tasks (
 id VARCHAR(36) PRIMARY KEY, owner_id VARCHAR(36) NOT NULL, client_request_id VARCHAR(128) NOT NULL,
 prompt VARCHAR(4000) NOT NULL, filters TEXT NOT NULL, domain VARCHAR(16) NOT NULL, status VARCHAR(32) NOT NULL,
 version BIGINT NOT NULL, grant_id VARCHAR(36) NOT NULL, grant_expires_at TIMESTAMP NOT NULL,
 created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL,
 UNIQUE (owner_id, client_request_id)
);
CREATE TABLE agent_control_outbox (
 event_id VARCHAR(36) PRIMARY KEY, task_id VARCHAR(36) NOT NULL, event_type VARCHAR(64) NOT NULL,
 payload TEXT NOT NULL, occurred_at TIMESTAMP NOT NULL, status VARCHAR(16) NOT NULL,
 attempts INT NOT NULL DEFAULT 0, lease_token VARCHAR(36), lease_until TIMESTAMP,
 next_attempt_at TIMESTAMP NOT NULL
);
CREATE INDEX idx_agent_outbox_pending ON agent_control_outbox(status, next_attempt_at);
CREATE TABLE agent_task_inputs (
 id VARCHAR(36) PRIMARY KEY, task_id VARCHAR(36) NOT NULL, content VARCHAR(4000) NOT NULL,
 created_at TIMESTAMP NOT NULL
);
CREATE TABLE agent_signal_cases (
 task_id VARCHAR(36) NOT NULL, source_event_id VARCHAR(100) NOT NULL,
 created_at TIMESTAMP NOT NULL, PRIMARY KEY (task_id, source_event_id)
);
