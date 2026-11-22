package cn.livestream.outbox;

import java.time.Instant;

public record OutboxEvent(
    String eventId,
    String eventType,
    int version,
    String aggregateId,
    Instant occurredAt,
    String payloadJson) {}
