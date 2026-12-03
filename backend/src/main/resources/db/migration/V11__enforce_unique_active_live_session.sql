-- Preflight: SELECT room_id, COUNT(*) FROM live_sessions WHERE ended_at IS NULL
-- GROUP BY room_id HAVING COUNT(*) > 1; resolve duplicates before applying.
CREATE UNIQUE INDEX uq_live_sessions_active_room ON live_sessions(active_room_id);
