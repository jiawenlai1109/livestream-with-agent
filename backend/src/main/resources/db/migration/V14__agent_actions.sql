CREATE TABLE agent_actions (
 id VARCHAR(36) PRIMARY KEY, task_id VARCHAR(36) NOT NULL, applicant_id VARCHAR(36) NOT NULL,
 grant_id VARCHAR(36) NOT NULL, event_id VARCHAR(100) NOT NULL, fingerprint VARCHAR(64) NOT NULL,
 proposal_key VARCHAR(128) NOT NULL, evidence_refs TEXT NOT NULL, reason VARCHAR(150) NOT NULL, status VARCHAR(24) NOT NULL, version BIGINT NOT NULL,
 approver_id VARCHAR(36), decision VARCHAR(16), decision_reason VARCHAR(150),
 created_at TIMESTAMP NOT NULL, expires_at TIMESTAMP NOT NULL, decided_at TIMESTAMP,
 receipt VARCHAR(32), executed_at TIMESTAMP,
 UNIQUE (task_id, proposal_key), UNIQUE (task_id, grant_id, event_id, fingerprint)
);
CREATE INDEX idx_agent_actions_status ON agent_actions(status, created_at);
