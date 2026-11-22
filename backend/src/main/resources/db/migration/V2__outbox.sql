CREATE TABLE outbox_events (
 event_id VARCHAR(100) PRIMARY KEY, event_type VARCHAR(100) NOT NULL, event_version INT NOT NULL,
 aggregate_id VARCHAR(100) NOT NULL, occurred_at TIMESTAMP(6) NOT NULL, payload_json TEXT NOT NULL,
 status VARCHAR(20) NOT NULL, attempts INT NOT NULL DEFAULT 0, next_attempt_at TIMESTAMP(6) NOT NULL,
 lease_token VARCHAR(36), lease_until TIMESTAMP(6), last_error VARCHAR(1000), sent_at TIMESTAMP(6)
);
CREATE INDEX outbox_ready_idx ON outbox_events(status, next_attempt_at, lease_until);
CREATE TABLE outbox_inbox (event_id VARCHAR(100) PRIMARY KEY, event_type VARCHAR(100) NOT NULL, consumed_at TIMESTAMP(6) NOT NULL);
CREATE TABLE outbox_consumer_failures (event_id VARCHAR(100) PRIMARY KEY, event_type VARCHAR(100) NOT NULL, attempts INT NOT NULL, last_error VARCHAR(1000), updated_at TIMESTAMP(6) NOT NULL);
