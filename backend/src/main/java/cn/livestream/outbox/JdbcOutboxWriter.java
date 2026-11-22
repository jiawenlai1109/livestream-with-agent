package cn.livestream.outbox;

import java.sql.Timestamp;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class JdbcOutboxWriter implements OutboxWriter {
  private final JdbcTemplate jdbc;

  public JdbcOutboxWriter(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void append(OutboxEvent event) {
    jdbc.update(
        "INSERT INTO outbox_events"
            + " (event_id,event_type,event_version,aggregate_id,occurred_at,payload_json,status,next_attempt_at)"
            + " VALUES (?,?,?,?,?,?,?,?)",
        event.eventId(),
        event.eventType(),
        event.version(),
        event.aggregateId(),
        Timestamp.from(event.occurredAt()),
        event.payloadJson(),
        "PENDING",
        Timestamp.from(java.time.Instant.now()));
  }
}
