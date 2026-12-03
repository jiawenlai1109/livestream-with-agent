package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@EnabledIfEnvironmentVariable(named = "LS_TEST_REDIS_PORT", matches = "[0-9]+")
@SpringBootTest(properties = "ls.campaign.redis.enabled=true")
class CampaignRedisTest {
  @DynamicPropertySource
  static void redis(DynamicPropertyRegistry registry) {
    registry.add("ls.campaign.redis.port", () -> System.getenv("LS_TEST_REDIS_PORT"));
  }

  @Autowired CampaignRedisLimiter redis;
  @Autowired CampaignPublicCache cache;

  @Test
  void concurrentRequestsShareAtomicLimit() throws Exception {
    String user = UUID.randomUUID().toString();
    assertTrue(redis.allow(UUID.randomUUID().toString()));
    var start = new CountDownLatch(1);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<Boolean>> results = new ArrayList<>();
      for (int i = 0; i < 50; i++) {
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  return redis.allow(user);
                }));
      }
      start.countDown();
      int allowed = 0;
      for (var result : results) if (result.get(10, TimeUnit.SECONDS)) allowed++;
      assertEquals(20, allowed);
    }
    assertTrue(redis.allow(UUID.randomUUID().toString()));
  }

  @Test
  void publicCacheCanBeFilledAndEvicted() {
    cache.put("{\"items\":[]}");
    assertEquals("{\"items\":[]}", cache.get());
    cache.evict();
    assertNull(cache.get());
  }
}
