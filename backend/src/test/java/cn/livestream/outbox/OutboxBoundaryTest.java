package cn.livestream.outbox;

import static org.junit.jupiter.api.Assertions.*;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
class OutboxBoundaryTest {
  @Autowired OutboxWriter writer;
  @Autowired JdbcTemplate jdbc;
  @Autowired TransactionTemplate tx;

  private OutboxEvent event() {
    return new OutboxEvent(UUID.randomUUID().toString(), "test.event", 1, "a", Instant.now(), "{}");
  }

  @Test
  void appendRequiresTransactionAndRollsBackWithBusiness() {
    OutboxEvent event = event();
    assertThrows(IllegalTransactionStateException.class, () -> writer.append(event));
    tx.executeWithoutResult(
        status -> {
          writer.append(event);
          status.setRollbackOnly();
        });
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM outbox_events WHERE event_id=?", Integer.class, event.eventId()));
    tx.executeWithoutResult(status -> writer.append(event));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM outbox_events WHERE event_id=?", Integer.class, event.eventId()));
  }

  @Test
  void duplicateSkipsCommittedWorkButRetriesAfterCommit() throws Exception {
    OutboxEvent event = event();
    AtomicInteger handles = new AtomicInteger();
    AtomicInteger callbacks = new AtomicInteger();
    OutboxHandler handler =
        new OutboxHandler() {
          public String eventType() {
            return "test.event";
          }

          public void handle(OutboxEvent e) {
            assertTrue(
                org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive());
            handles.incrementAndGet();
          }

          public void afterCommit(OutboxEvent e) {
            assertFalse(
                org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive());
            assertEquals(
                1,
                jdbc.queryForObject(
                    "SELECT COUNT(*) FROM outbox_inbox WHERE event_id=?",
                    Integer.class,
                    e.eventId()));
            if (callbacks.incrementAndGet() == 1) throw new IllegalStateException("temporary");
          }
        };
    OutboxConsumer consumer = new OutboxConsumer(jdbc, tx, List.of(handler));
    AtomicInteger acks = new AtomicInteger();
    AtomicInteger rejects = new AtomicInteger();
    Channel channel =
        (Channel)
            Proxy.newProxyInstance(
                Channel.class.getClassLoader(),
                new Class<?>[] {Channel.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("basicAck")) {
                    assertEquals(2, callbacks.get());
                    assertEquals(
                        1,
                        jdbc.queryForObject(
                            "SELECT COUNT(*) FROM outbox_inbox WHERE event_id=?",
                            Integer.class,
                            event.eventId()));
                    acks.incrementAndGet();
                  }
                  if (method.getName().equals("basicReject") && Boolean.TRUE.equals(args[1]))
                    rejects.incrementAndGet();
                  return null;
                });
    MessageProperties properties = new MessageProperties();
    properties.setDeliveryTag(1);
    properties.setMessageId(event.eventId());
    properties.setReceivedRoutingKey("test.event");
    properties.setReceivedExchange("livestream.events");
    String payload =
        "{\"eventId\":\""
            + event.eventId()
            + "\",\"eventType\":\"test.event\",\"version\":1,\"aggregateId\":\"a\",\"occurredAt\":\""
            + event.occurredAt()
            + "\",\"payload\":{}}";
    Message message = new Message(payload.getBytes(StandardCharsets.UTF_8), properties);
    consumer.receive(message, channel);
    assertEquals(1, rejects.get());
    consumer.receive(message, channel);
    assertEquals(1, acks.get());
    assertEquals(1, handles.get());
    assertEquals(2, callbacks.get());
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "LS_TEST_RABBIT_PORT", matches = "\\d+")
  void brokerRedeliversWhenTheChannelClosesAfterDatabaseCommit() throws Exception {
    ConnectionFactory factory = new ConnectionFactory();
    factory.setHost("127.0.0.1");
    factory.setPort(Integer.parseInt(System.getenv("LS_TEST_RABBIT_PORT")));
    factory.setUsername(System.getenv("LS_TEST_RABBIT_USER"));
    factory.setPassword(System.getenv("LS_TEST_RABBIT_PASSWORD"));
    factory.setAutomaticRecoveryEnabled(false);

    OutboxEvent event = event();
    String routingKey = "test.ack." + event.eventId();
    var body =
        ("{\"eventId\":\""
                + event.eventId()
                + "\",\"eventType\":\""
                + routingKey
                + "\",\"version\":1,\"aggregateId\":\"qa\",\"occurredAt\":\""
                + event.occurredAt()
                + "\",\"payload\":{}}")
            .getBytes(StandardCharsets.UTF_8);
    AtomicInteger durableHandlerCalls = new AtomicInteger();
    AtomicInteger committedCallbacks = new AtomicInteger();
    OutboxHandler handler =
        new OutboxHandler() {
          public String eventType() {
            return routingKey;
          }

          public void handle(OutboxEvent received) {
            durableHandlerCalls.incrementAndGet();
          }

          public void afterCommit(OutboxEvent received) {
            assertInboxContains(received.eventId());
            committedCallbacks.incrementAndGet();
          }
        };
    OutboxConsumer consumer = new OutboxConsumer(jdbc, tx, List.of(handler));
    try (var connection = factory.newConnection();
        var channel = connection.createChannel()) {
      channel.exchangeDeclare("livestream.events", "topic", true);
      String queue = channel.queueDeclare("", false, true, true, Map.of()).getQueue();
      channel.queueBind(queue, "livestream.events", routingKey);
      channel.confirmSelect();
      channel.basicPublish(
          "livestream.events",
          routingKey,
          true,
          new AMQP.BasicProperties.Builder().messageId(event.eventId()).build(),
          body);
      channel.waitForConfirmsOrDie(5000);

      var firstChannel = connection.createChannel();
      GetResponse first = firstChannel.basicGet(queue, false);
      assertNotNull(first);
      assertFalse(first.getEnvelope().isRedeliver());
      Channel interruptBeforeAck =
          (Channel)
              Proxy.newProxyInstance(
                  Channel.class.getClassLoader(),
                  new Class<?>[] {Channel.class},
                  (proxy, method, arguments) -> {
                    assertEquals("basicAck", method.getName());
                    assertInboxContains(event.eventId());
                    assertEquals(1, committedCallbacks.get());
                    firstChannel.abort();
                    throw new IOException("QA channel closed before ACK");
                  });
      assertThrows(
          IOException.class, () -> consumer.receive(fromBroker(first), interruptBeforeAck));
      assertInboxContains(event.eventId());

      GetResponse second = channel.basicGet(queue, false);
      assertNotNull(second);
      assertTrue(second.getEnvelope().isRedeliver());
      consumer.receive(fromBroker(second), channel);
      assertEquals(1, durableHandlerCalls.get());
      assertEquals(2, committedCallbacks.get());
      assertNull(channel.basicGet(queue, false));
    }
  }

  private void assertInboxContains(String eventId) {
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM outbox_inbox WHERE event_id=?", Integer.class, eventId));
  }

  private Message fromBroker(GetResponse response) {
    MessageProperties properties = new MessageProperties();
    properties.setDeliveryTag(response.getEnvelope().getDeliveryTag());
    properties.setReceivedExchange(response.getEnvelope().getExchange());
    properties.setReceivedRoutingKey(response.getEnvelope().getRoutingKey());
    properties.setMessageId(response.getProps().getMessageId());
    return new Message(response.getBody(), properties);
  }
}
