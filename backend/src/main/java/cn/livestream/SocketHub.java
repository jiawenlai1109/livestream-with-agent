package cn.livestream;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.*;
import org.springframework.http.server.*;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.*;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;
import java.util.zip.GZIPOutputStream;
import tools.jackson.databind.ObjectMapper;

@Configuration
@EnableWebSocket
@EnableScheduling
class SocketConfig implements WebSocketConfigurer {
  final SocketHub hub;
  final State state;
  final Map<String, Deque<Long>> attempts = new HashMap<>();
  private final String defaultVisitorSecret = UUID.randomUUID().toString();

  @Value("${ls.cookie-secure}")
  boolean secure;

  @Value("${ls.origin}")
  String origin;

  @Value("${ls.socket.handshakes-per-minute:60}")
  int handshakesPerMinute;

  @Value("${ls.socket.visitor-secret:}")
  String visitorSecret;

  SocketConfig(SocketHub h, State s) {
    hub = h;
    state = s;
  }

  synchronized boolean allow(String ip) {
    long now = System.currentTimeMillis();
    attempts
        .entrySet()
        .removeIf(e -> e.getValue().isEmpty() || e.getValue().peekLast() < now - 60000);
    Deque<Long> q = attempts.computeIfAbsent(ip, k -> new ArrayDeque<>());
    while (!q.isEmpty() && q.peekFirst() < now - 60000) q.removeFirst();
    if (q.size() >= handshakesPerMinute) return false;
    q.addLast(now);
    return true;
  }

  private String signVisitor(String id) {
    try {
      var mac = javax.crypto.Mac.getInstance("HmacSHA256");
      var secret = visitorSecret.isBlank() ? defaultVisitorSecret : visitorSecret;
      mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
      return HexFormat.of().formatHex(mac.doFinal(id.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    } catch (java.security.GeneralSecurityException failure) {
      throw new IllegalStateException(failure);
    }
  }

  private String visitorId(String cookie) {
    if (cookie == null || cookie.length() != 101 || cookie.charAt(36) != '.') return null;
    String id = cookie.substring(0, 36);
    if (!id.matches("[0-9a-f-]{36}")) return null;
    return java.security.MessageDigest.isEqual(signVisitor(id).getBytes(java.nio.charset.StandardCharsets.US_ASCII),
        cookie.substring(37).getBytes(java.nio.charset.StandardCharsets.US_ASCII)) ? id : null;
  }

  public void registerWebSocketHandlers(WebSocketHandlerRegistry r) {
    r.addHandler(hub, "/ws/v1")
        .setHandshakeHandler(new DefaultHandshakeHandler() {
          @Override
          protected List<WebSocketExtension> filterRequestedExtensions(ServerHttpRequest request,
              List<WebSocketExtension> requested, List<WebSocketExtension> supported) {
            String protocols = request.getHeaders().getFirst("Sec-WebSocket-Protocol");
            if (protocols != null && Arrays.stream(protocols.split(",")).map(String::trim)
                .anyMatch(SocketHub.BATCH_PROTOCOL::equals)) return List.of();
            return super.filterRequestedExtensions(request, requested, supported);
          }
        })
        .addInterceptors(
            new HandshakeInterceptor() {
              public boolean beforeHandshake(
                  ServerHttpRequest req,
                  ServerHttpResponse res,
                  WebSocketHandler h,
                  Map<String, Object> attrs) {
                if (!origin.equals(req.getHeaders().getOrigin())) {
                  res.setStatusCode(HttpStatus.FORBIDDEN);
                  return false;
                }
                if (!allow(
                    req.getRemoteAddress() == null
                        ? "unknown"
                        : req.getRemoteAddress().getAddress().getHostAddress())) {
                  res.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
                  return false;
                }
                String token = null, visitor = null;
                for (String header : req.getHeaders().getOrEmpty(HttpHeaders.COOKIE))
                  for (String part : header.split(";")) {
                    String[] p = part.trim().split("=", 2);
                    if (p.length == 2 && p[0].equals("LS_SESSION")) token = p[1];
                    if (p.length == 2 && p[0].equals("LS_VISITOR")) visitor = p[1];
                  }
                if (token != null) {
                  var session = state.session(token);
                  if (session == null) {
                    res.setStatusCode(HttpStatus.UNAUTHORIZED);
                    return false;
                  }
                  attrs.put("token", token);
                  attrs.put("session", session);
                  return true;
                }
                String id = visitorId(visitor);
                if (id == null) {
                  id = UUID.randomUUID().toString();
                  res.getHeaders()
                      .add(
                          HttpHeaders.SET_COOKIE,
                          "LS_VISITOR="
                              + id + "." + signVisitor(id)
                              + "; Path=/; HttpOnly; "
                              + (secure ? "Secure; " : "")
                              + "SameSite=Lax");
                }
                attrs.put("visitor", id);
                return true;
              }

              public void afterHandshake(
                  ServerHttpRequest r, ServerHttpResponse s, WebSocketHandler h, Exception e) {}
            })
        .setAllowedOrigins(origin);
  }
}

@Component
class SocketHub extends TextWebSocketHandler implements SubProtocolCapable {
  final State state;
  final ObjectMapper json = new ObjectMapper();

  @Value("${ls.chat-limit}")
  int limit;

  @Value("${ls.chat-length}")
  int length;

  @Value("${ls.socket-timeout-seconds}")
  int timeout;

  @Value("${ls.socket-queue-capacity:128}")
  int queueCapacity;

  @Value("${ls.socket.max-connections:10000}")
  int maxConnections;

  static final String BATCH_PROTOCOL = "ls.chat-batch.v1";
  private static final int MAX_PENDING_CHAT = 8192;
  final Map<String, Conn> conns = new ConcurrentHashMap<>();
  final Map<RoomKey, Set<Conn>> rooms = new ConcurrentHashMap<>();
  final Map<String, Deque<Long>> rates = new HashMap<>();
  private final BlockingQueue<ChatFrame> pending = new ArrayBlockingQueue<>(MAX_PENDING_CHAT);
  private final AtomicInteger connections = new AtomicInteger();
  private final LongAdder accepted = new LongAdder();
  private final LongAdder limited = new LongAdder();
  private final LongAdder dropped = new LongAdder();
  private final LongAdder sent = new LongAdder();
  private final LongAdder slow = new LongAdder();
  private final ObjectProvider<SocketCluster> cluster;
  private final ChatReportProof reportProof;
  private final ChatAcceptanceMeter chatMeter;

  private record RoomKey(String room, String session) {}
  private record ChatFrame(RoomKey room, String json) {}
  private record Delivery(WebSocketMessage<?> message, int size) {}

  static class Conn {
    final WebSocketSession socket;
    final String token;
    final String tokenHash;
    final boolean batch;
    String identity;
    Instant expires;
    RoomKey room;
    volatile long last = System.currentTimeMillis();
    final LinkedHashSet<String> requests = new LinkedHashSet<>();
    final BlockingQueue<Delivery> outbound;
    Thread writer;

    Conn(WebSocketSession s, int capacity) {
      socket = s;
      outbound = new ArrayBlockingQueue<>(capacity);
      token = (String) s.getAttributes().get("token");
      tokenHash = token == null ? null : TradeService.keyHash(token);
      identity = (String) s.getAttributes().get("visitor");
      batch = BATCH_PROTOCOL.equals(s.getAcceptedProtocol());
    }
  }

  SocketHub(State s, ObjectProvider<SocketCluster> cluster, ChatReportProof reportProof,
      ChatAcceptanceMeter chatMeter) {
    state = s;
    this.cluster = cluster;
    this.reportProof = reportProof;
    this.chatMeter = chatMeter;
  }

  @Override
  public List<String> getSubProtocols() {
    return List.of(BATCH_PROTOCOL);
  }

  @Override
  public void afterConnectionEstablished(WebSocketSession s) throws Exception {
    s.setTextMessageSizeLimit(8192);
    Conn c = new Conn(s, queueCapacity);
    if (c.token != null) {
      var session = (State.Session) s.getAttributes().get("session");
      if (session == null) session = state.session(c.token);
      if (session == null) {
        s.close(CloseStatus.POLICY_VIOLATION);
        return;
      }
      c.identity = session.user().userId();
      c.expires = session.expires();
    }
    if (connections.incrementAndGet() > maxConnections) {
      connections.decrementAndGet();
      s.close(new CloseStatus(1013));
      return;
    }
    synchronized (c) {
      conns.put(s.getId(), c);
      c.writer = Thread.startVirtualThread(() -> drain(c));
    }
  }

  @Override
  public void afterConnectionClosed(WebSocketSession s, CloseStatus status) {
    Conn c = conns.get(s.getId());
    if (c != null) remove(c);
  }

  private boolean remove(Conn c) {
    synchronized (c) {
      if (!conns.remove(c.socket.getId(), c)) return false;
      leave(c);
      connections.decrementAndGet();
      if (c.writer != null) c.writer.interrupt();
      for (Delivery frame : c.outbound) dropped.add(frame.size());
      c.outbound.clear();
      return true;
    }
  }

  private void close(Conn c, CloseStatus status) {
    if (!remove(c)) return;
    Thread.startVirtualThread(
        () -> {
          try {
            c.socket.close(status);
          } catch (IOException ignored) {
          }
        });
  }

  void drain(Conn c) {
    Delivery delivery = null;
    try {
      while (c.socket.isOpen()) {
        delivery = c.outbound.take();
        var message = delivery.message();
        c.socket.sendMessage(message instanceof BinaryMessage binary
            ? new BinaryMessage(binary.getPayload().asReadOnlyBuffer()) : message);
        sent.add(delivery.size());
        delivery = null;
      }
    } catch (Exception e) {
      if (delivery != null) dropped.add(delivery.size());
    } finally {
      close(c, new CloseStatus(1013));
    }
  }

  void send(Conn c, Map<String, Object> v) {
    offer(c, new Delivery(new TextMessage(json.writeValueAsString(v)), 0));
  }

  private void offer(Conn c, Delivery delivery) {
    if (c.outbound.offer(delivery)) return;
    dropped.add(delivery.size());
    slow.increment();
    close(c, new CloseStatus(1013));
  }

  void err(Conn c, String rid, String code, String client) {
    var m = new LinkedHashMap<String, Object>();
    m.put("type", "error");
    m.put("requestId", rid);
    m.put("code", code);
    m.put("message", code);
    if (client != null && !client.isBlank()) m.put("clientMessageId", client);
    send(c, m);
  }

  @Override
  protected void handleTextMessage(WebSocketSession ws, TextMessage message) {
    Conn c = conns.get(ws.getId());
    if (c == null) return;
    Map<String, Object> event;
    synchronized (c) {
      if (conns.get(ws.getId()) != c) return;
      event = command(c, message);
    }
    if (event != null) emit(event);
  }

  private Map<String, Object> command(Conn c, TextMessage message) {
    c.last = System.currentTimeMillis();
    if (c.expires != null && !c.expires.isAfter(Instant.now())) {
      close(c, CloseStatus.POLICY_VIOLATION);
      return null;
    }
    Map<String, Object> m;
    try {
      m = json.readValue(message.getPayload(), Map.class);
    } catch (Exception e) {
      close(c, CloseStatus.POLICY_VIOLATION);
      return null;
    }
    Object rid0 = m.get("requestId");
    if (!(rid0 instanceof String rid) || rid.isBlank()) {
      close(c, CloseStatus.POLICY_VIOLATION);
      return null;
    }
    String type = m.get("type") instanceof String t ? t : "";
    if (!type.equals("ping") && c.token != null && state.token(c.token) == null) {
      close(c, CloseStatus.POLICY_VIOLATION);
      return null;
    }
    String client = m.get("clientMessageId") instanceof String x ? x : null;
    if (!c.requests.add(rid)) {
      err(c, rid, "INVALID_REQUEST", client);
      return null;
    }
    if (c.requests.size() > 256) c.requests.removeFirst();
    Set<String> fields =
        switch (type) {
          case "ping" -> Set.of("type", "requestId");
          case "subscribe", "unsubscribe" -> Set.of("type", "requestId", "roomId", "sessionId");
          case "chat.send" ->
              Set.of("type", "requestId", "clientMessageId", "roomId", "sessionId", "text");
          default -> Set.of();
        };
    if (!m.keySet().equals(fields)
        || m.values().stream().anyMatch(v -> !(v instanceof String) || ((String) v).isEmpty())) {
      err(c, rid, "INVALID_REQUEST", client);
      return null;
    }
    if (type.equals("ping")) {
      send(c, Map.of("type", "pong", "requestId", rid, "serverTime", Instant.now().toString()));
      return null;
    }
    String room = (String) m.get("roomId"), sid = (String) m.get("sessionId");
    var key = new RoomKey(room, sid);
    if (type.equals("unsubscribe")) {
      if (!key.equals(c.room)) {
        err(c, rid, "NOT_SUBSCRIBED", null);
        return null;
      }
      leave(c);
      send(c, Map.of("type", "unsubscribed", "requestId", rid, "roomId", room, "sessionId", sid));
      return null;
    }
    State.Room r;
    try {
      r = state.room(room);
    } catch (ApiError e) {
      err(c, rid, "STALE_SESSION", client);
      return null;
    }
    if (!sid.equals(r.sessionId()) || !r.status().equals("LIVE")) {
      err(c, rid, "STALE_SESSION", client);
      return null;
    }
    if (type.equals("subscribe")) {
      if (c.room != null) {
        err(c, rid, "ALREADY_SUBSCRIBED", null);
        return null;
      }
      c.room = key;
      rooms.compute(key, (ignored, members) -> {
        var group = members == null ? ConcurrentHashMap.<Conn>newKeySet() : members;
        group.add(c);
        return group;
      });
      send(c, Map.of("type", "subscribed", "requestId", rid, "roomId", room, "sessionId", sid));
      return null;
    }
    if (c.token == null) {
      err(c, rid, "UNAUTHENTICATED", client);
      return null;
    }
    if (!key.equals(c.room)) {
      err(c, rid, "NOT_SUBSCRIBED", client);
      return null;
    }
    if (state.muted(room, c.identity)) {
      err(c, rid, "MUTED", client);
      return null;
    }
    String text = (String) m.get("text");
    if (text.isBlank() || text.codePointCount(0, text.length()) > length) {
      err(c, rid, "INVALID_MESSAGE", client);
      return null;
    }
    if (!allowChat(c.identity)) {
      limited.increment();
      err(c, rid, "RATE_LIMITED", client);
      return null;
    }
    String mid = UUID.randomUUID().toString();
    Instant acceptedAt = Instant.now();
    String sentAt = acceptedAt.toString();
    String evidence = reportProof.sign(new ChatReportProof.Message(mid, room, sid, c.identity, text, sentAt));
    accepted.increment();
    chatMeter.accept(room, sid, acceptedAt.toEpochMilli());
    send(
        c,
        Map.of(
            "type",
            "chat.accepted",
            "requestId",
            rid,
            "clientMessageId",
            client,
            "messageId",
            mid,
            "roomId",
            room,
            "sessionId",
            sid));
    return Map.<String, Object>of(
            "type",
            "chat.message",
            "messageId",
            mid,
            "clientMessageId",
            client,
            "roomId",
            room,
            "sessionId",
            sid,
            "userId",
            c.identity,
            "text",
            text,
            "sentAt",
            sentAt,
            "reportProof",
            evidence);
  }

  private boolean allowChat(String identity) {
    long now = System.currentTimeMillis();
    synchronized (rates) {
      var queue = rates.computeIfAbsent(identity, key -> new ArrayDeque<>());
      while (!queue.isEmpty() && queue.peekFirst() <= now - 1000) queue.removeFirst();
      if (queue.size() >= limit) return false;
      queue.addLast(now);
      return true;
    }
  }

  private void leave(Conn c) {
    if (c.room == null) return;
    rooms.computeIfPresent(c.room, (key, members) -> {
      members.remove(c);
      return members.isEmpty() ? null : members;
    });
    c.room = null;
  }

  private void emit(Map<String, Object> frame) {
    receive(frame);
    var bus = cluster.getIfAvailable();
    if (bus != null) bus.publish(frame);
  }

  void receive(Map<String, Object> frame) {
    var key = new RoomKey((String) frame.get("roomId"), (String) frame.get("sessionId"));
    switch ((String) frame.get("type")) {
      case "chat.message" -> {
        var members = rooms.get(key);
        if (members == null) return;
        String text = json.writeValueAsString(frame);
        if (members.stream().noneMatch(c -> c.batch)) {
          broadcast(key, List.of(new Delivery(new TextMessage(text), 1)), null);
        } else if (!pending.offer(new ChatFrame(key, text))) {
          dropped.increment();
        }
      }
      case "gift.display" -> broadcast(key, List.of(new Delivery(new TextMessage(json.writeValueAsString(frame)), 0)), null);
      case "room.closed" -> {
        var members = rooms.get(key);
        if (members == null) return;
        var message = new Delivery(new TextMessage(json.writeValueAsString(frame)), 0);
        for (Conn c : members) {
          synchronized (c) {
            if (!key.equals(c.room)) continue;
            leave(c);
            offer(c, message);
          }
        }
      }
      case "auth.revoked" -> {
        for (Conn c : conns.values())
          if (Objects.equals(c.tokenHash, frame.get("tokenHash"))) close(c, CloseStatus.POLICY_VIOLATION);
      }
      default -> throw new IllegalArgumentException("Unsupported socket fanout event");
    }
  }

  @Scheduled(fixedDelay = 50, scheduler = "socketScheduler")
  void flushChat() {
    if (pending.isEmpty()) return;
    var messages = new ArrayList<ChatFrame>();
    pending.drainTo(messages, 2048);
    var grouped = new LinkedHashMap<RoomKey, List<String>>();
    for (ChatFrame frame : messages)
      grouped.computeIfAbsent(frame.room(), key -> new ArrayList<>()).add(frame.json());
    grouped.forEach((key, frames) -> {
      for (int start = 0; start < frames.size(); start += 64) {
        var chunk = frames.subList(start, Math.min(start + 64, frames.size()));
        var single = chunk.stream().map(text -> new Delivery(new TextMessage(text), 1)).toList();
        Delivery batch = single.size() == 1 ? single.getFirst() : compressedBatch(chunk);
        broadcast(key, single, batch);
      }
    });
  }

  private Delivery compressedBatch(List<String> chunk) {
    String text = "{\"type\":\"chat.batch\",\"items\":[" + String.join(",", chunk) + "]}";
    var bytes = new ByteArrayOutputStream();
    try (var gzip = new GZIPOutputStream(bytes)) {
      gzip.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    } catch (IOException failure) {
      // The backing stream is entirely in memory, but text batches remain wire compatible.
      return new Delivery(new TextMessage(text), chunk.size());
    }
    return new Delivery(new BinaryMessage(bytes.toByteArray()), chunk.size());
  }

  private void broadcast(RoomKey key, List<Delivery> single, Delivery batch) {
    var members = rooms.get(key);
    if (members == null) return;
    for (Conn c : members) {
      synchronized (c) {
        if (!key.equals(c.room)) continue;
        if (c.batch && batch != null) {
          offer(c, batch);
        } else {
          for (Delivery delivery : single) {
            offer(c, delivery);
            if (!key.equals(c.room)) break;
          }
        }
      }
    }
  }

  Set<String> identities(String room) {
    var identities = new HashSet<String>();
    rooms.forEach((key, members) -> {
      if (room.equals(key.room()))
        for (Conn c : members) if (c.identity != null) identities.add(c.identity);
    });
    return identities;
  }

  Map<String, Set<String>> presence() {
    var snapshot = new HashMap<String, Set<String>>();
    rooms.forEach((key, members) -> {
      var identities = snapshot.computeIfAbsent(key.room(), ignored -> new HashSet<>());
      for (Conn c : members) if (c.identity != null) identities.add(c.identity);
    });
    return snapshot;
  }

  int count(String room) {
    var people = identities(room);
    var bus = cluster.getIfAvailable();
    if (bus != null) bus.addRecentPresence(room, people);
    return people.size();
  }

  void closed(String room, String sid, String reason) {
    emit(Map.of("type", "room.closed", "eventId", UUID.randomUUID().toString(),
        "roomId", room, "sessionId", sid, "reason", reason));
  }

  void giftDisplay(String room, String sid, Map<String, Object> event) {
    var current = state.room(room);
    if ("LIVE".equals(current.status()) && sid.equals(current.sessionId())) emit(event);
  }

  void closeToken(String token) {
    closeTokenHash(TradeService.keyHash(token));
  }

  void closeTokenHash(String hash) {
    emit(Map.of("type", "auth.revoked", "tokenHash", hash));
  }

  Map<String, Long> metrics() {
    return Map.of("activeConnections", (long) connections.get(), "subscribedConnections",
        rooms.values().stream().mapToLong(Set::size).sum(), "acceptedChat", accepted.sum(),
        "rateLimitedChat", limited.sum(), "deliveredChat", sent.sum(), "droppedChat", dropped.sum(),
        "slowClientCloses", slow.sum(), "pendingChat", (long) pending.size());
  }

  @Scheduled(fixedDelay = 5000, scheduler = "socketScheduler")
  void reap() {
    long now = System.currentTimeMillis();
    for (Conn c : conns.values())
      if (now - c.last > timeout * 1000L) close(c, CloseStatus.GOING_AWAY);
    synchronized (rates) {
      rates.entrySet().removeIf(e -> e.getValue().isEmpty() || e.getValue().peekLast() < now - 1000);
    }
  }
}
