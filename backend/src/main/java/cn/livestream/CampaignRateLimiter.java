package cn.livestream;

import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
class CampaignRateLimiter {
  private static final Logger log = LoggerFactory.getLogger(CampaignRateLimiter.class);
  private final CampaignRedisLimiter redis;
  private final Map<String, Deque<Long>> local = new HashMap<>();
  private long lastWarning;
  private long nextSweep;

  @Autowired
  CampaignRateLimiter(ObjectProvider<CampaignRedisLimiter> redis) {
    this(redis.getIfAvailable());
  }

  CampaignRateLimiter(CampaignRedisLimiter redis) {
    this.redis = redis;
  }

  void limit(String user) {
    if (redis != null) {
      Boolean allowed = null;
      try {
        allowed = redis.allow(user);
      } catch (RuntimeException failure) {
        warn(failure);
      }
      if (allowed != null) {
        if (!allowed) throw new ApiError(429, "RATE_LIMITED");
        return;
      }
    }
    localLimit(user);
  }

  private synchronized void warn(RuntimeException failure) {
    long now = System.currentTimeMillis();
    if (now - lastWarning >= 30000) {
      log.warn("Redis campaign rate limit unavailable; using local limit: {}", failure.toString());
      lastWarning = now;
    }
  }

  private synchronized void localLimit(String user) {
    long now = System.currentTimeMillis();
    if (now >= nextSweep) {
      local.entrySet().removeIf(e -> e.getValue().isEmpty() || e.getValue().peekLast() <= now - 1000);
      nextSweep = now + 1000;
    }
    Deque<Long> times = local.computeIfAbsent(user, ignored -> new ArrayDeque<>());
    while (!times.isEmpty() && times.peekFirst() <= now - 1000) times.removeFirst();
    if (times.size() >= 20) throw new ApiError(429, "RATE_LIMITED");
    times.addLast(now);
  }
}
