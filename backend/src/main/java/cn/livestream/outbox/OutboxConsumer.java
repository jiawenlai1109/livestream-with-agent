package cn.livestream.outbox;

import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "ls.messaging.enabled", havingValue = "true")
public class OutboxConsumer {
  public static final int MAX_FAILURES = 5;
  private static final Logger log = LoggerFactory.getLogger(OutboxConsumer.class);
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transaction;
  private final List<OutboxHandler> handlers;
  private final ObjectMapper json = new ObjectMapper();

  public OutboxConsumer(
      JdbcTemplate jdbc, TransactionTemplate transaction, List<OutboxHandler> handlers) {
    this.jdbc = jdbc;
    this.transaction = transaction;
    this.handlers = handlers;
  }

  @RabbitListener(queues = "livestream.m2", containerFactory = "outboxListenerFactory")
  public void receive(Message message, Channel channel) throws IOException {
    long tag = message.getMessageProperties().getDeliveryTag();
    OutboxEvent event;
    try {
      var body = json.readTree(message.getBody());
      event =
          new OutboxEvent(
              body.required("eventId").asText(),
              body.required("eventType").asText(),
              body.required("version").asInt(),
              body.required("aggregateId").asText(),
              Instant.parse(body.required("occurredAt").asText()),
              json.writeValueAsString(body.required("payload")));
      String route = message.getMessageProperties().getReceivedRoutingKey();
      String exchange = message.getMessageProperties().getReceivedExchange();
      if (event.eventId().isBlank()
          || event.eventId().length() > 100
          || event.version() != 1
          || !event.eventId().equals(message.getMessageProperties().getMessageId())
          || !event.eventType().equals(route)
          || !"livestream.events".equals(exchange)
          || !body.required("payload").isObject()) {
        throw new IllegalArgumentException("Invalid event envelope");
      }
    } catch (Exception e) {
      log.error("Invalid message sent to dead letter queue: {}", e.toString());
      channel.basicReject(tag, false);
      return;
    }
    try {
      List<OutboxHandler> matching =
          handlers.stream().filter(h -> h.eventType().equals(event.eventType())).toList();
      if (matching.size() != 1)
        throw new IllegalStateException("Expected exactly one handler for " + event.eventType());
      OutboxHandler handler = matching.getFirst();
      transaction.executeWithoutResult(
          status -> {
            try {
              jdbc.update(
                  "INSERT INTO outbox_inbox(event_id,event_type,consumed_at) VALUES (?,?,?)",
                  event.eventId(),
                  event.eventType(),
                  Timestamp.from(Instant.now()));
            } catch (DuplicateKeyException duplicate) {
              String existing =
                  jdbc.queryForObject(
                      "SELECT event_type FROM outbox_inbox WHERE event_id=? FOR UPDATE",
                      String.class,
                      event.eventId());
              if (!event.eventType().equals(existing))
                throw new IllegalStateException("Conflicting event ID");
              return;
            }
            handler.handle(event);
          });
      handler.afterCommit(event);
      jdbc.update("DELETE FROM outbox_consumer_failures WHERE event_id=?", event.eventId());
    } catch (Exception e) {
      log.warn("Consumer failed for {}: {}", event.eventId(), e.toString());
      Failure result;
      try {
        result = recordFailure(event, e);
      } catch (Exception failure) {
        log.error("Could not persist consumer failure; requeueing", failure);
        channel.basicNack(tag, false, true);
        return;
      }
      if (result.attempts() >= MAX_FAILURES) {
        log.error("Consumer retry exhausted for event {} type {}", event.eventId(), event.eventType());
        channel.basicReject(tag, false);
      } else if (result.scheduled()) {
        channel.basicAck(tag, false);
      } else {
        channel.basicReject(tag, true);
      }
      return;
    }
    // ACK is transport-only: if it fails, let the container recover and broker redeliver.
    channel.basicAck(tag, false);
  }

  private record Failure(int attempts, boolean scheduled) {}

  private Failure recordFailure(OutboxEvent event, Exception failure) {
    Failure result =
        transaction.execute(
            status -> {
              boolean stored = !jdbc.queryForList(
                  "SELECT event_id FROM outbox_events WHERE event_id=? AND event_type=? FOR UPDATE",
                  event.eventId(), event.eventType()).isEmpty();
              String error = failure.toString();
              if (error.length() > 1000) error = error.substring(0, 1000);
              Timestamp now = Timestamp.from(Instant.now());
              int updated =
                  jdbc.update(
                      "UPDATE outbox_consumer_failures SET"
                          + " attempts=attempts+1,last_error=?,updated_at=? WHERE event_id=?",
                      error,
                      now,
                      event.eventId());
              if (updated == 0) {
                try {
                  jdbc.update(
                      "INSERT INTO"
                          + " outbox_consumer_failures(event_id,event_type,attempts,last_error,updated_at)"
                          + " VALUES (?,?,1,?,?)",
                      event.eventId(),
                      event.eventType(),
                      error,
                      now);
                } catch (DuplicateKeyException duplicate) {
                  jdbc.update(
                      "UPDATE outbox_consumer_failures SET"
                          + " attempts=attempts+1,last_error=?,updated_at=? WHERE event_id=?",
                      error,
                      now,
                      event.eventId());
                }
              }
              int attempts = jdbc.queryForObject(
                  "SELECT attempts FROM outbox_consumer_failures WHERE event_id=? FOR UPDATE",
                  Integer.class,
                  event.eventId());
              boolean scheduled = stored && attempts < MAX_FAILURES;
              if (scheduled) {
                jdbc.update("UPDATE outbox_events SET status='PENDING',attempts=0,next_attempt_at=?,"
                        + " lease_token=NULL,lease_until=NULL WHERE event_id=?",
                    Timestamp.from(now.toInstant().plusSeconds(1L << (attempts - 1))), event.eventId());
              }
              return new Failure(attempts, scheduled);
            });
    if (result == null) throw new IllegalStateException("Failure transaction returned no result");
    return result;
  }
}
