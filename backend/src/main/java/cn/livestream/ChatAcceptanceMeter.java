package cn.livestream;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.springframework.stereotype.Component;

/** Bounded, per-process source acceptance counts; relay and socket writes are not counted here. */
@Component
class ChatAcceptanceMeter {
  static final int RETENTION_SECONDS = 1800;
  private static final int MAX_SERIES = 512;
  private final String instanceId = UUID.randomUUID().toString();
  private final LongSupplier clock;
  private final long startedSecond;
  private final Map<Key, Series> series = new HashMap<>();
  private long lastOverflowSecond = Long.MIN_VALUE;

  ChatAcceptanceMeter() { this(System::currentTimeMillis); }

  ChatAcceptanceMeter(LongSupplier clock) {
    this.clock = clock;
    this.startedSecond = Math.floorDiv(clock.getAsLong() + 999, 1000);
  }

  private record Key(String room, String session) {}
  private static class Series {
    final long[] seconds = new long[RETENTION_SECONDS];
    final long[] counts = new long[RETENTION_SECONDS];
    long lastSecond;
  }

  synchronized void accept(String room, String session, long timestampMs) {
    long second = Math.floorDiv(timestampMs, 1000);
    var key = new Key(room, session);
    var value = series.get(key);
    if (value == null) {
      if (series.size() >= MAX_SERIES) {
        series.entrySet().removeIf(entry -> entry.getValue().lastSecond < second - RETENTION_SECONDS);
        if (series.size() >= MAX_SERIES) {
          lastOverflowSecond = Math.max(lastOverflowSecond, second);
          return;
        }
      }
      value = new Series();
      series.put(key, value);
    }
    value.lastSecond = Math.max(value.lastSecond, second);
    int slot = (int) Math.floorMod(second, RETENTION_SECONDS);
    if (value.seconds[slot] > second) {
      lastOverflowSecond = Math.max(lastOverflowSecond, value.seconds[slot]);
      return;
    }
    if (value.seconds[slot] != second) {
      value.seconds[slot] = second;
      value.counts[slot] = 0;
    }
    value.counts[slot]++;
  }

  synchronized Map<String, Object> snapshot(String room, String session, long startMs, long endMs) {
    long start = startMs / 1000, end = endMs / 1000;
    long now = clock.getAsLong() / 1000;
    boolean complete = start >= startedSecond && start >= now - RETENTION_SECONDS
        && end <= now && lastOverflowSecond < start;
    long accepted = 0;
    var value = series.get(new Key(room, session));
    if (value != null) {
      for (long second = start; second < end; second++) {
        int slot = (int) Math.floorMod(second, RETENTION_SECONDS);
        if (value.seconds[slot] == second) accepted += value.counts[slot];
      }
    }
    return Map.of("instanceId", instanceId, "startMs", startMs, "endMs", endMs,
        "acceptedChat", accepted, "complete", complete);
  }
}
