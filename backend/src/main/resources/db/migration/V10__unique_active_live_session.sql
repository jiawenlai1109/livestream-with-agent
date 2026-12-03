-- Existing active sessions are preserved; V11 will reject duplicate active rooms.
ALTER TABLE live_sessions ADD COLUMN active_room_id VARCHAR(36)
  GENERATED ALWAYS AS (CASE WHEN ended_at IS NULL THEN room_id ELSE NULL END);
