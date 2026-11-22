package cn.livestream.outbox;

public interface OutboxWriter {
  /** Append to the current business transaction. */
  void append(OutboxEvent event);
}
