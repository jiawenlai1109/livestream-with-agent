package cn.livestream.outbox;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Component
@ConditionalOnProperty(name = "ls.messaging.enabled", havingValue = "true")
public class OutboxRelay {
  private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
  private final JdbcTemplate jdbc;
  private final RabbitTemplate rabbit;
  private final ObjectMapper json = new ObjectMapper();
  private final int batchSize;

  private record Publication(String id, String token, CorrelationData correlation, long deadline) {}

  public OutboxRelay(JdbcTemplate jdbc, RabbitTemplate rabbit,
      @Value("${ls.messaging.batch-size:40}") int batchSize) {
    this.jdbc = jdbc;
    this.rabbit = rabbit;
    this.batchSize = Math.clamp(batchSize, 1, 120);
  }

  @Scheduled(fixedDelayString = "${ls.messaging.poll-delay-ms:1000}")
  public void poll() {
    try {
      Instant now = Instant.now();
      List<String> ids =
          jdbc.queryForList(
              "SELECT event_id FROM outbox_events WHERE status='PENDING' AND next_attempt_at<=? AND"
                  + " (lease_until IS NULL OR lease_until<?) ORDER BY next_attempt_at LIMIT ?",
              String.class,
              Timestamp.from(now),
              Timestamp.from(now),
              batchSize);
      var submitted = new ArrayList<Publication>();
      for (String id : ids) {
        Publication publication = submit(id);
        if (publication != null) submitted.add(publication);
      }
      for (Publication publication : submitted) finish(publication);
    } catch (Exception e) {
      log.warn("Outbox poll failed: {}", e.toString());
    }
  }

  private Publication submit(String id) {
    String token = UUID.randomUUID().toString();
    Instant now = Instant.now();
    int claimed =
        jdbc.update(
            "UPDATE outbox_events SET lease_token=?,lease_until=? WHERE event_id=? AND"
                + " status='PENDING' AND next_attempt_at<=? AND (lease_until IS NULL OR"
                + " lease_until<?)",
            token,
            Timestamp.from(now.plusSeconds(60)),
            id,
            Timestamp.from(now),
            Timestamp.from(now));
    if (claimed == 0) return null;
    try {
      OutboxEvent event =
          jdbc.queryForObject(
              "SELECT event_id,event_type,event_version,aggregate_id,occurred_at,payload_json FROM"
                  + " outbox_events WHERE event_id=? AND lease_token=?",
              (rs, n) ->
                  new OutboxEvent(
                      rs.getString(1),
                      rs.getString(2),
                      rs.getInt(3),
                      rs.getString(4),
                      rs.getTimestamp(5).toInstant(),
                      rs.getString(6)),
              id,
              token);
      ObjectNode body = json.createObjectNode();
      body.put("eventId", event.eventId());
      body.put("eventType", event.eventType());
      body.put("version", event.version());
      body.put("aggregateId", event.aggregateId());
      body.put("occurredAt", event.occurredAt().toString());
      var payload = json.readTree(event.payloadJson());
      if (!payload.isObject())
        throw new IllegalArgumentException("Event payload must be an object");
      body.set("payload", payload);
      MessageProperties properties = new MessageProperties();
      properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
      properties.setContentEncoding("UTF-8");
      properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
      properties.setMessageId(id);
      CorrelationData correlation = new CorrelationData(id);
      rabbit.send(
          "livestream.events",
          event.eventType(),
          new Message(json.writeValueAsBytes(body), properties),
          correlation);
      return new Publication(id, token, correlation, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
    } catch (Exception error) {
      reschedule(id, token, error);
      return null;
    }
  }

  private void finish(Publication publication) {
    String id = publication.id();
    String token = publication.token();
    CorrelationData correlation = publication.correlation();
    try {
      var confirm = correlation.getFuture().get(Math.max(0, publication.deadline() - System.nanoTime()), TimeUnit.NANOSECONDS);
      var returned = correlation.getReturned();
      if (returned != null)
        throw new IllegalStateException("Publish returned: " + returned.getReplyText());
      if (!confirm.ack()) throw new IllegalStateException("Publish rejected: " + confirm.reason());
      jdbc.update(
          "UPDATE outbox_events SET"
              + " status='SENT',sent_at=?,lease_token=NULL,lease_until=NULL,last_error=NULL WHERE"
              + " event_id=? AND lease_token=?",
          Timestamp.from(Instant.now()),
          id,
          token);
    } catch (Exception error) {
      reschedule(id, token, error);
    }
  }

  private void reschedule(String id, String token, Exception failure) {
      log.warn("Outbox publish {} failed: {}", id, failure.toString());
      String error = failure.toString();
      if (error.length() > 1000) error = error.substring(0, 1000);
      int failures = jdbc.queryForList("SELECT attempts FROM outbox_events WHERE event_id=? AND lease_token=?",
          Integer.class, id, token).stream().findFirst().orElse(0) + 1;
      String next = failures >= 8 ? "DEAD" : "PENDING";
      if (next.equals("DEAD")) log.error("Outbox publish retry exhausted for event {}", id);
      jdbc.update(
          "UPDATE outbox_events SET"
              + " status=?,attempts=attempts+1,next_attempt_at=?,last_error=?,lease_token=NULL,lease_until=NULL"
              + " WHERE event_id=? AND lease_token=?",
          next,
          Timestamp.from(Instant.now().plusSeconds(Math.min(60, 1L << Math.min(failures - 1, 6)))),
          error,
          id,
          token);
  }
}
