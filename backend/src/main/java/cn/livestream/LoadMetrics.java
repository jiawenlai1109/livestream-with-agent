package cn.livestream;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 20)
class TradeOutcomeMetrics extends OncePerRequestFilter {
  private final Map<String, LongAdder> counts = new ConcurrentHashMap<>();

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
      FilterChain chain) throws ServletException, IOException {
    String path = request.getRequestURI();
    String kind = null;
    if (path.startsWith("/api/v1/gifts")) kind = "gift";
    else if (path.startsWith("/api/v1/seckill/") || path.startsWith("/api/v1/campaigns/") && path.contains("/attempts"))
      kind = "seckill";
    else if (path.startsWith("/api/v1/recharges") || path.equals("/api/v1/payments/simulated/notifications"))
      kind = "payment";
    if (kind == null) {
      chain.doFilter(request, response);
      return;
    }
    int status = 500;
    try {
      chain.doFilter(request, response);
      status = response.getStatus();
    } finally {
      String operation = request.getMethod().equals("GET") ? "query" : "write";
      counts.computeIfAbsent(kind + "." + operation + "." + status, ignored -> new LongAdder()).increment();
    }
  }

  Map<String, Long> values() {
    var result = new java.util.TreeMap<String, Long>();
    counts.forEach((key, value) -> result.put(key, value.sum()));
    return result;
  }
}

@RestController
class LoadMetrics {
  private final State state;
  private final SocketHub socket;
  private final ObjectProvider<SocketCluster> cluster;
  private final TradeOutcomeMetrics outcomes;
  private final ChatAcceptanceMeter chatMeter;

  LoadMetrics(State state, SocketHub socket, ObjectProvider<SocketCluster> cluster,
      TradeOutcomeMetrics outcomes, ChatAcceptanceMeter chatMeter) {
    this.state = state;
    this.socket = socket;
    this.cluster = cluster;
    this.outcomes = outcomes;
    this.chatMeter = chatMeter;
  }

  @GetMapping("/api/v1/ops/chat-metrics")
  Object chatSnapshot(HttpServletRequest request, @RequestParam(required = false) String roomId,
      @RequestParam(required = false) String sessionId, @RequestParam(required = false) String startMs,
      @RequestParam(required = false) String endMs) {
    state.operator(state.require(request));
    long start = Long.parseLong(startMs), end = Long.parseLong(endMs);
    if (roomId == null || roomId.isBlank() || roomId.length() > 36
        || sessionId == null || sessionId.isBlank() || sessionId.length() > 36
        || start < 0 || end <= start || start % 1000 != 0 || end % 1000 != 0
        || end - start > ChatAcceptanceMeter.RETENTION_SECONDS * 1000L)
      throw new ApiError(400, "INVALID_REQUEST");
    return chatMeter.snapshot(roomId, sessionId, start, end);
  }

  @GetMapping("/api/v1/ops/load-metrics")
  Object snapshot(HttpServletRequest request) {
    state.operator(state.require(request));
    var longest = state.db.queryForObject("select min(occurred_at) from outbox_events where status='PENDING'", java.sql.Timestamp.class);
    var now = java.time.Instant.now();
    long age = longest == null ? 0 : Math.max(0, java.time.Duration.between(longest.toInstant(), now).toMillis());
    var result = new LinkedHashMap<String, Object>();
    result.put("at", now.toString());
    result.put("socket", socket.metrics());
    var bus = cluster.getIfAvailable();
    result.put("socketRelayErrors", bus == null ? 0 : bus.failures());
    result.put("tradeOutcomes", outcomes.values());
    result.put("outboxPending", count("select count(*) from outbox_events where status='PENDING'"));
    result.put("outboxOldestMs", age);
    result.put("outboxPublisherDead", count("select count(*) from outbox_events where status='DEAD'"));
    result.put("consumerDead", count("select count(*) from outbox_consumer_failures where attempts>=5"));
    result.put("compensationOpen", count("select count(*) from compensation_tasks where status<>'DONE'"));
    result.put("reconciliationOpen", count("select count(*) from reconciliation_issues where status='OPEN'"));
    result.put("inventory", state.db.queryForMap("select coalesce(sum(total_stock),0) published,"
      + " coalesce(sum(available_stock),0) available from campaigns"));
    return result;
  }

  private long count(String sql) { return state.db.queryForObject(sql, Long.class); }
}
