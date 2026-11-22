package cn.livestream.outbox;

import java.sql.Timestamp;
import java.time.Instant;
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

  public OutboxRelay(JdbcTemplate jdbc, RabbitTemplate rabbit) {
    this.jdbc = jdbc;
    this.rabbit = rabbit;
  }

  @Scheduled(fixedDelayString = "${ls.messaging.poll-delay-ms:1000}")
  public void poll() {
    try {
      Instant now = Instant.now();
      List<String> ids =
          jdbc.queryForList(
              "SELECT event_id FROM outbox_events WHERE status='PENDING' AND next_attempt_at<=? AND"
                  + " (lease_until IS NULL OR lease_until<?) ORDER BY next_attempt_at LIMIT 20",
              String.class,
              Timestamp.from(now),
              Timestamp.from(now));
      for (String id : ids) publish(id);
    } catch (Exception e) {
      log.warn("Outbox poll failed: {}", e.toString());
    }
  }

  void publish(String id) {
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
    if (claimed == 0) return;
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
      var confirm = correlation.getFuture().get(5, TimeUnit.SECONDS);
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
    } catch (Exception e) {
      log.warn("Outbox publish {} failed: {}", id, e.toString());
      String error = e.toString();
      if (error.length() > 1000) error = error.substring(0, 1000);
      jdbc.update(
          "UPDATE outbox_events SET"
              + " attempts=attempts+1,next_attempt_at=?,last_error=?,lease_token=NULL,lease_until=NULL"
              + " WHERE event_id=? AND lease_token=?",
          Timestamp.from(Instant.now().plusSeconds(5)),
          error,
          id,
          token);
    }
  }
}
