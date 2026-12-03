-- Keep original task creation params immutable for clientRequestId idempotency.
-- Effective parameters are separately amended by the authorized human owner.
ALTER TABLE agent_tasks ADD COLUMN effective_domain VARCHAR(16);
ALTER TABLE agent_tasks ADD COLUMN effective_filters TEXT;
