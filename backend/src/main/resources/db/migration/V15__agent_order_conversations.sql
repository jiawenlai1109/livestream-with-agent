CREATE TABLE agent_conversations (
 id VARCHAR(36) PRIMARY KEY,
 owner_id VARCHAR(36) NOT NULL,
 anchor_task_id VARCHAR(36) NOT NULL UNIQUE,
 order_kind VARCHAR(16) NOT NULL,
 order_id VARCHAR(36) NOT NULL,
 FOREIGN KEY (anchor_task_id) REFERENCES agent_tasks(id)
);

CREATE TABLE agent_conversation_turns (
 conversation_id VARCHAR(36) NOT NULL,
 turn_number BIGINT NOT NULL,
 task_id VARCHAR(36) NOT NULL UNIQUE,
 request_key VARCHAR(64),
 PRIMARY KEY (conversation_id, turn_number),
 UNIQUE (conversation_id, request_key),
 FOREIGN KEY (conversation_id) REFERENCES agent_conversations(id),
 FOREIGN KEY (task_id) REFERENCES agent_tasks(id)
);
