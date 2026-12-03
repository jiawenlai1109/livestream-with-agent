CREATE TABLE account_sessions (
    token_hash CHAR(64) PRIMARY KEY,
    user_id VARCHAR(36) NOT NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    FOREIGN KEY (user_id) REFERENCES accounts(id) ON DELETE CASCADE
);
CREATE INDEX account_session_expiry ON account_sessions(expires_at);

CREATE TABLE gift_refunds (
    order_id VARCHAR(36) PRIMARY KEY,
    status VARCHAR(20) NOT NULL,
    requested_by VARCHAR(36) NOT NULL,
    approved_by VARCHAR(36),
    executed_by VARCHAR(36),
    amount_coins BIGINT,
    original_ledger_id VARCHAR(36),
    reversal_ledger_id VARCHAR(36) UNIQUE,
    updated_at TIMESTAMP(6) NOT NULL,
    FOREIGN KEY (order_id) REFERENCES gift_orders(id),
    FOREIGN KEY (original_ledger_id) REFERENCES wallet_ledger(id),
    FOREIGN KEY (reversal_ledger_id) REFERENCES wallet_ledger(id)
);
CREATE TABLE anchor_income_reversals (
    order_id VARCHAR(36) PRIMARY KEY,
    amount_coins BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    FOREIGN KEY (order_id) REFERENCES anchor_income(order_id)
);

CREATE TABLE ops_audit (
    id VARCHAR(36) PRIMARY KEY,
    actor_id VARCHAR(36) NOT NULL,
    audit_action VARCHAR(40) NOT NULL,
    target_id VARCHAR(100) NOT NULL,
    reason VARCHAR(200) NOT NULL,
    result VARCHAR(30) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL
);
CREATE INDEX ops_audit_time ON ops_audit(created_at,id);

CREATE TABLE reconciliation_issues (
    id VARCHAR(36) PRIMARY KEY,
    issue_type VARCHAR(30) NOT NULL,
    subject_id VARCHAR(100) NOT NULL,
    expected_value VARCHAR(150) NOT NULL,
    actual_value VARCHAR(150) NOT NULL,
    status VARCHAR(12) NOT NULL,
    assignee_id VARCHAR(36),
    first_seen_at TIMESTAMP(6) NOT NULL,
    checked_at TIMESTAMP(6) NOT NULL,
    UNIQUE(issue_type,subject_id)
);
CREATE TABLE ops_job_locks (job_name VARCHAR(40) PRIMARY KEY);
INSERT INTO ops_job_locks(job_name) VALUES ('RECONCILE');

CREATE TABLE compensation_tasks (
    event_id VARCHAR(100) PRIMARY KEY,
    status VARCHAR(20) NOT NULL,
    attempts INT NOT NULL,
    next_attempt_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    FOREIGN KEY (event_id) REFERENCES outbox_events(event_id)
);
CREATE INDEX compensation_ready ON compensation_tasks(status,next_attempt_at);
CREATE INDEX outbox_sent_scan ON outbox_events(status,sent_at);
