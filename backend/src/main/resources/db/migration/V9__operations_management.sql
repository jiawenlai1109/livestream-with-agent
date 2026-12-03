CREATE TABLE account_blocks (
    user_id VARCHAR(36) PRIMARY KEY,
    blocked_at TIMESTAMP(6) NOT NULL,
    FOREIGN KEY (user_id) REFERENCES accounts(id)
);
INSERT INTO ops_job_locks(job_name) VALUES ('ACCOUNT_MANAGEMENT');

CREATE TABLE chat_report_keys (
    key_id INT PRIMARY KEY,
    secret VARCHAR(64) NOT NULL
);
CREATE TABLE chat_report_cases (
    message_id VARCHAR(36) PRIMARY KEY,
    room_id VARCHAR(36) NOT NULL,
    session_id VARCHAR(36) NOT NULL,
    sender_id VARCHAR(36) NOT NULL,
    message_text VARCHAR(8192) NOT NULL,
    sent_at TIMESTAMP(6) NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    reviewed_by VARCHAR(36),
    review_reason VARCHAR(200),
    reviewed_at TIMESTAMP(6),
    mute_until TIMESTAMP(6),
    FOREIGN KEY (room_id) REFERENCES rooms(id),
    FOREIGN KEY (session_id) REFERENCES live_sessions(id),
    FOREIGN KEY (sender_id) REFERENCES accounts(id),
    FOREIGN KEY (reviewed_by) REFERENCES accounts(id)
);
CREATE INDEX chat_report_queue ON chat_report_cases(status,created_at,message_id);
CREATE TABLE chat_reports (
    message_id VARCHAR(36) NOT NULL,
    reporter_id VARCHAR(36) NOT NULL,
    category VARCHAR(16) NOT NULL,
    detail VARCHAR(200) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (message_id,reporter_id),
    FOREIGN KEY (message_id) REFERENCES chat_report_cases(message_id),
    FOREIGN KEY (reporter_id) REFERENCES accounts(id)
);
