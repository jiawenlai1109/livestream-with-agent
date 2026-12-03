package cn.livestream;

import jakarta.annotation.PreDestroy;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
class SocketScheduling {
  @Bean
  ThreadPoolTaskScheduler socketScheduler() {
    var scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(2);
    scheduler.setThreadNamePrefix("socket-");
    return scheduler;
  }

  @Bean
  ThreadPoolTaskScheduler socketRelayScheduler() {
    var scheduler = new ThreadPoolTaskScheduler();
    scheduler.setThreadNamePrefix("socket-relay-");
    return scheduler;
  }

  @Bean
  ThreadPoolTaskScheduler taskScheduler() {
    var scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(4);
    scheduler.setThreadNamePrefix("jobs-");
    return scheduler;
  }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ls.socket.redis.enabled", havingValue = "true")
class SocketRedisConfiguration {
  @Bean
  RedisMessageListenerContainer socketEvents(RedisConnectionFactory factory, SocketCluster cluster) {
    var container = new RedisMessageListenerContainer();
    container.setConnectionFactory(factory);
    container.setTaskExecutor(cluster.receiveExecutor);
    container.setSubscriptionExecutor(new org.springframework.core.task.SimpleAsyncTaskExecutor("socket-subscription-"));
    container.addMessageListener((message, pattern) -> cluster.receive(message.getBody()),
        new ChannelTopic(cluster.channel));
    return container;
  }
}

@Component
@ConditionalOnProperty(name = "ls.socket.redis.enabled", havingValue = "true")
class SocketCluster {
  final String channel;
  private final String node = UUID.randomUUID().toString();
  private final StringRedisTemplate redis;
  private final ObjectProvider<SocketHub> hub;
  private final ObjectMapper json = new ObjectMapper();
  private final LongAdder failures = new LongAdder();
  private final ArrayBlockingQueue<Map<String, Object>> pendingChats = new ArrayBlockingQueue<>(8192);
  private final ThreadPoolExecutor sendExecutor = worker("socket-redis-out-");
  final ThreadPoolExecutor receiveExecutor = worker("socket-redis-in-");
  private final Map<String, Presence> nodes = new ConcurrentHashMap<>();

  private record Envelope(String node, Map<String, Object> frame) {}
  private record Presence(long timestamp, Map<String, Set<String>> rooms) {}

  SocketCluster(StringRedisTemplate redis, ObjectProvider<SocketHub> hub,
      @Value("${ls.socket.redis.channel:livestream:socket:v1}") String channel) {
    this.redis = redis;
    this.hub = hub;
    this.channel = channel;
  }

  private ThreadPoolExecutor worker(String prefix) {
    return new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8192),
        Thread.ofVirtual().name(prefix, 0).factory(), (task, pool) -> failures.increment());
  }

  void publish(Map<String, Object> frame) {
    if ("chat.message".equals(frame.get("type"))) {
      if (!pendingChats.offer(frame)) failures.increment();
      return;
    }
    send(frame, 1);
  }

  @Scheduled(fixedDelay = 25, scheduler = "socketRelayScheduler")
  void relayChats() {
    if (pendingChats.isEmpty()) return;
    var batch = new ArrayList<Map<String, Object>>();
    pendingChats.drainTo(batch, 256);
    send(Map.of("type", "chat.relay", "items", batch), batch.size());
  }

  private void send(Map<String, Object> frame, int count) {
    sendExecutor.execute(() -> {
      try {
        redis.convertAndSend(channel, json.writeValueAsString(new Envelope(node, frame)));
      } catch (RuntimeException error) {
        failures.add(count);
      }
    });
  }

  void receive(byte[] payload) {
    try {
      Envelope envelope = json.readValue(payload, Envelope.class);
      if (node.equals(envelope.node())) return;
      if ("chat.relay".equals(envelope.frame().get("type"))) {
        receiveChats(envelope.frame());
        return;
      }
      if ("presence".equals(envelope.frame().get("type"))) {
        var rooms = new java.util.HashMap<String, Set<String>>();
        if (envelope.frame().get("rooms") instanceof Map<?, ?> source)
          source.forEach((key, identities) -> {
            if (key instanceof String id && identities instanceof java.util.List<?> values) {
              var users = new HashSet<String>();
              values.forEach(identity -> { if (identity instanceof String user) users.add(user); });
              rooms.put(id, users);
            }
          });
        nodes.put(envelope.node(), new Presence(System.currentTimeMillis(), rooms));
      } else {
        hub.getObject().receive(envelope.frame());
      }
    } catch (RuntimeException error) {
      failures.increment();
    }
  }

  @SuppressWarnings("unchecked")
  private void receiveChats(Map<String, Object> frame) {
    if (!(frame.get("items") instanceof List<?> events)) return;
    var destination = hub.getObject();
    for (Object event : events)
      if (event instanceof Map<?, ?> chat && "chat.message".equals(chat.get("type")))
        destination.receive((Map<String, Object>) chat);
  }

  @Scheduled(fixedDelay = 5000, scheduler = "socketScheduler")
  void publishPresence() {
    long cutoff = System.currentTimeMillis() - 15000;
    nodes.entrySet().removeIf(entry -> entry.getValue().timestamp() < cutoff);
    publish(Map.of("type", "presence", "rooms", hub.getObject().presence()));
  }

  void addRecentPresence(String room, Set<String> identities) {
    long cutoff = System.currentTimeMillis() - 15000;
    nodes.values().forEach(snapshot -> {
      if (snapshot.timestamp() >= cutoff)
        identities.addAll(snapshot.rooms().getOrDefault(room, Set.of()));
    });
  }

  long failures() { return failures.sum(); }

  @PreDestroy
  void shutdown() {
    sendExecutor.shutdownNow();
    receiveExecutor.shutdownNow();
  }
}
