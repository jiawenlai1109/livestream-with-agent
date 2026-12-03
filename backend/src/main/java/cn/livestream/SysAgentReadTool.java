package cn.livestream;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Read-only local evidence. Counters are capped to keep diagnostic queries bounded. */
@Component
public class SysAgentReadTool implements AgentReadTool {
  private final JdbcTemplate db;
  private final SocketHub socket;
  private final TradeOutcomeMetrics outcomes;
  private final SysAgentSampler sampler;
  private final ChatAcceptanceMeter chat;
  public SysAgentReadTool(JdbcTemplate db, SocketHub socket, TradeOutcomeMetrics outcomes, SysAgentSampler sampler, ChatAcceptanceMeter chat) {
    this.db=db; this.socket=socket; this.outcomes=outcomes; this.sampler=sampler; this.chat=chat;
  }
  public String toolId() { return "get_system_snapshot"; }
  public Map<String,Object> query(Map<String,Object> filters, int pageSize, String cursor) {
    if (filters == null || pageSize < 1 || (cursor != null && !cursor.isEmpty()) ||
        !(filters.isEmpty() || filters.keySet().equals(Set.of("from", "to")) || filters.keySet().equals(Set.of("from", "to", "roomId", "sessionId"))))
      throw new IllegalArgumentException("Expected empty filters or UTC from/to, without cursor");
    if (!filters.isEmpty()) {
      Instant from=parse(filters.get("from")), to=parse(filters.get("to"));
      if (!to.isAfter(from) || Duration.between(from,to).compareTo(Duration.ofDays(31))>0)
        throw new IllegalArgumentException("Window must be positive and at most 31 days");
      if (filters.containsKey("roomId")) {
        if (!(filters.get("roomId") instanceof String room) || room.isBlank() || room.length()>36 ||
            !(filters.get("sessionId") instanceof String session) || session.isBlank() || session.length()>36 ||
            Duration.between(from,to).compareTo(Duration.ofSeconds(ChatAcceptanceMeter.RETENTION_SECONDS))>0 ||
            from.getNano()!=0 || to.getNano()!=0 || from.isBefore(Instant.EPOCH))
          throw new IllegalArgumentException("Invalid chat scope or window");
        try {
          var sample=chat.snapshot(room,session,from.toEpochMilli(),to.toEpochMilli());
          return Map.of("items",List.of(Map.of("observed_at",Instant.now().toString(), "scope","local_process", "process_epoch",sampler.epoch(), "metrics",Map.of("chat_acceptance",sample), "limitations",List.of("Accepted chat counts are local to one process, not delivery or cluster totals; completeness is the meter's local retention coverage only."))), "complete",false);
        } catch (ArithmeticException ex) { throw new IllegalArgumentException("Invalid chat window",ex); }
      }
      return Map.of("items",List.of(Map.of("observed_at",Instant.now().toString(), "scope","local_process", "process_epoch",sampler.epoch(), "metrics",Map.of("sampling_enabled",sampler.enabled, "samples",sampler.window(from,to)), "limitations",List.of("Only optional local in-memory samples are available; sampling may be missing, evicted or reset on restart. No cluster or complete window coverage is implied."))), "complete",false);
    }
    var item = new LinkedHashMap<String,Object>();
    item.put("observed_at", Instant.now().toString());
    item.put("scope", "local_process");
    item.put("process_epoch", sampler.epoch());
    var metrics = new LinkedHashMap<String,Object>();
    metrics.put("socket",socket.metrics());
    metrics.put("trade_outcomes",outcomes.values());
    var limitations = new ArrayList<String>(List.of(
      "Socket and HTTP counters are cumulative since this process started; resets and rates cannot be inferred from one sample.",
      "Other nodes, historical samples, latency percentiles, CPU, logs and root causes are unavailable.",
      "Database counts are capped at 1000 and indicate current backlog, not event rates."));
    try {
      db.queryForObject("select 1", Integer.class);
      item.put("readiness", Map.of("status","UP", "check","database select 1"));
      var counts = new LinkedHashMap<String,Object>();
      counts.put("outbox_pending", capped("select 1 from outbox_events where status='PENDING' limit 1001"));
      counts.put("outbox_dead", capped("select 1 from outbox_events where status='DEAD' limit 1001"));
      counts.put("consumer_dead", capped("select 1 from outbox_consumer_failures where attempts>=5 limit 1001"));
      counts.put("compensation_open", capped("select 1 from compensation_tasks where status<>'DONE' limit 1001"));
      counts.put("reconciliation_open", capped("select 1 from reconciliation_issues where status='OPEN' limit 1001"));
      metrics.put("database_backlog",counts);
    } catch (DataAccessException ex) {
      item.putIfAbsent("readiness", Map.of("status","DOWN", "check","database select 1"));
      limitations.add("Database readiness or backlog query failed; backlog evidence is unavailable.");
    }
    item.put("metrics",metrics); item.put("limitations",limitations);
    return Map.of("items",List.of(item),"complete",false);
  }
  private Map<String,Object> capped(String sql) {
    int n=db.query(sql, rs -> { int count=0; while(rs.next()) count++; return count; });
    return Map.of("count",Math.min(n,1000),"capped",n>1000);
  }
  private static Instant parse(Object value) {
    if (!(value instanceof String s) || !s.endsWith("Z")) throw new IllegalArgumentException("UTC timestamp required");
    try { return Instant.parse(s); } catch (RuntimeException e) { throw new IllegalArgumentException("UTC timestamp required",e); }
  }
}
