package cn.livestream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ChatAcceptanceMeterTest {
  @Test
  void countsOnlyMatchingRoomSessionAndHalfOpenSeconds() {
    var meter = new ChatAcceptanceMeter();
    long start = (System.currentTimeMillis() / 1000 - 3) * 1000;
    meter.accept("room", "session", start);
    meter.accept("room", "session", start + 1999);
    meter.accept("room", "session", start + 2000);
    meter.accept("room", "other", start);
    meter.accept("other", "session", start);
    var result = meter.snapshot("room", "session", start, start + 2000);
    assertEquals(2L, result.get("acceptedChat"));
    assertFalse((Boolean) result.get("complete")); // This window predates the process.
    assertNotEquals(result.get("instanceId"), new ChatAcceptanceMeter().snapshot(
        "room", "session", start, start + 2000).get("instanceId"));
  }

  @Test
  void reportsCapacityOverflowInsteadOfPresentingUndercountAsComplete() {
    var clock = new AtomicLong(10_000);
    var meter = new ChatAcceptanceMeter(clock::get);
    long second = 11_000;
    for (int i = 0; i < 512; i++) meter.accept("room" + i, "session", second);
    clock.set(12_000);
    assertTrue((Boolean) meter.snapshot("room0", "session", second, second + 1000).get("complete"));
    meter.accept("room512", "session", second);
    assertFalse((Boolean) meter.snapshot("room512", "session", second, second + 1000).get("complete"));
  }
}
