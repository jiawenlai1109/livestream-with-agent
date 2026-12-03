package cn.livestream;

import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Optional bounded local observations; never persisted or shared between processes. */
@Component
class SysAgentSampler {
  private final SocketHub socket;
  private final TradeOutcomeMetrics outcomes;
  private final String epoch=UUID.randomUUID().toString();
  private final Deque<Map<String,Object>> samples=new ArrayDeque<>();
  @Value("${ls.agent.system-sampling-enabled:false}") boolean enabled;
  SysAgentSampler(SocketHub socket, TradeOutcomeMetrics outcomes) { this.socket=socket; this.outcomes=outcomes; }
  @Scheduled(fixedDelayString="${ls.agent.system-sampling-interval-ms:10000}")
  synchronized void sample() {
    if (!enabled) return;
    if (samples.size() == 180) samples.removeFirst();
    samples.addLast(Map.of("observed_at", Instant.now().toString(), "process_epoch",epoch,
        "socket",socket.metrics(), "trade_outcomes",outcomes.values()));
  }
  synchronized List<Map<String,Object>> window(Instant from, Instant to) {
    return samples.stream().filter(p -> { Instant at=Instant.parse((String)p.get("observed_at")); return !at.isBefore(from) && at.isBefore(to); }).toList();
  }
  String epoch() { return epoch; }
}
