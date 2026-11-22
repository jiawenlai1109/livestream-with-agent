package cn.livestream.outbox;

public interface OutboxHandler {
  String eventType();

  /** Persist side effects in the consumer transaction. */
  void handle(OutboxEvent event);

  /** Deliver retry-safe side effects after the consumer transaction commits. */
  default void afterCommit(OutboxEvent event) {}
}
