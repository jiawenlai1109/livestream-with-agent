package cn.livestream;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
class OperationsAudit {
  private final State state;

  OperationsAudit(State state) {
    this.state = state;
  }

  void add(State.User actor, String action, String target, String reason, String result) {
    state.db.update(
        "insert into ops_audit(id,actor_id,audit_action,target_id,reason,result,created_at)"
            + " values (?,?,?,?,?,?,?)",
        state.id(),
        actor.userId(),
        action,
        target,
        reason,
        result,
        Timestamp.from(Instant.now()));
  }

  Map<String, Object> view(Map<String, Object> row) {
    var result = new LinkedHashMap<String, Object>();
    row.forEach(
        (key, value) ->
            result.put(key.toLowerCase(Locale.ROOT), value instanceof Timestamp time ? time.toInstant().toString() : value));
    return result;
  }
}
