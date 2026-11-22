package cn.livestream;

import java.io.IOException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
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
import tools.jackson.databind.ObjectMapper;

@Configuration
@EnableWebSocket
@EnableScheduling
class SocketConfig implements WebSocketConfigurer {
  final SocketHub hub;
  final State state;
  final Map<String, String> visitors = new ConcurrentHashMap<>();
  final Map<String, Deque<Long>> attempts = new HashMap<>();

  @Value("${ls.cookie-secure}")
  boolean secure;

  @Value("${ls.origin}")
  String origin;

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
    if (q.size() >= 60) return false;
    q.addLast(now);
    return true;
  }

  public void registerWebSocketHandlers(WebSocketHandlerRegistry r) {
    r.addHandler(hub, "/ws/v1")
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
                if (token != null && state.token(token) == null) {
                  res.setStatusCode(HttpStatus.UNAUTHORIZED);
                  return false;
                }
                if (token != null) attrs.put("token", token);
                // Anonymous IDs are server generated and bound to this handshake; not accepted from
                // query parameters.
                if (visitor == null || !visitors.containsKey(visitor)) {
                  visitor = UUID.randomUUID().toString() + UUID.randomUUID();
                  visitors.put(visitor, UUID.randomUUID().toString());
                  res.getHeaders()
                      .add(
                          HttpHeaders.SET_COOKIE,
                          "LS_VISITOR="
                              + visitor
                              + "; Path=/; HttpOnly; "
                              + (secure ? "Secure; " : "")
                              + "SameSite=Lax");
                }
                attrs.put("visitor", visitors.get(visitor));
                return true;
              }

              public void afterHandshake(
                  ServerHttpRequest r, ServerHttpResponse s, WebSocketHandler h, Exception e) {}
            })
        .setAllowedOrigins(origin);
  }
}

@Component
class SocketHub extends TextWebSocketHandler {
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

  final Map<String, Conn> conns = new HashMap<>();
  final Map<String, Deque<Long>> rates = new HashMap<>();

  static class Conn {
    WebSocketSession socket;
    String token, identity, room, sid;
    long last = System.currentTimeMillis();
    Set<String> requests = new HashSet<>();
    BlockingQueue<String> outbound;
    Thread writer;

    Conn(WebSocketSession s, int capacity) {
      socket = s;
      outbound = new ArrayBlockingQueue<>(capacity);
      token = (String) s.getAttributes().get("token");
      identity = (String) s.getAttributes().get("visitor");
    }
  }

  SocketHub(State s) {
    state = s;
  }

  @Override
  public synchronized void afterConnectionEstablished(WebSocketSession s) throws Exception {
    if (conns.size() >= 10000) {
      s.close(new CloseStatus(1013));
      return;
    }
    s.setTextMessageSizeLimit(8192);
    Conn c = new Conn(s, queueCapacity);
    if (c.token != null) {
      var u = state.token(c.token);
      if (u == null) {
        s.close(CloseStatus.POLICY_VIOLATION);
        return;
      }
      c.identity = u.userId();
    }
    conns.put(s.getId(), c);
    c.writer = Thread.startVirtualThread(() -> drain(c));
  }

  @Override
  public synchronized void afterConnectionClosed(WebSocketSession s, CloseStatus status) {
    Conn c = conns.remove(s.getId());
    if (c != null && c.writer != null) c.writer.interrupt();
  }

  void drop(Conn c) {
    conns.remove(c.socket.getId());
    if (c.writer != null) c.writer.interrupt();
    Thread.startVirtualThread(
        () -> {
          try {
            c.socket.close(new CloseStatus(1013));
          } catch (IOException ignored) {
          }
        });
  }

  void drain(Conn c) {
    try {
      while (c.socket.isOpen()) {
        String message = c.outbound.take();
        c.socket.sendMessage(new TextMessage(message));
      }
    } catch (Exception e) {
      synchronized (this) {
        if (conns.get(c.socket.getId()) == c) drop(c);
      }
    }
  }

  void send(Conn c, Map<String, Object> v) {
    try {
      if (!c.outbound.offer(json.writeValueAsString(v))) drop(c);
    } catch (Exception e) {
      drop(c);
    }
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
  protected synchronized void handleTextMessage(WebSocketSession ws, TextMessage message)
      throws Exception {
    Conn c = conns.get(ws.getId());
    if (c == null) return;
    c.last = System.currentTimeMillis();
    if (c.token != null && state.token(c.token) == null) {
      ws.close(CloseStatus.POLICY_VIOLATION);
      conns.remove(ws.getId());
      return;
    }
    Map<String, Object> m;
    try {
      m = json.readValue(message.getPayload(), Map.class);
    } catch (Exception e) {
      ws.close(CloseStatus.POLICY_VIOLATION);
      return;
    }
    Object rid0 = m.get("requestId");
    if (!(rid0 instanceof String rid) || rid.isBlank()) {
      ws.close(CloseStatus.POLICY_VIOLATION);
      return;
    }
    String type = m.get("type") instanceof String t ? t : "";
    String client = m.get("clientMessageId") instanceof String x ? x : null;
    if (!c.requests.add(rid) || c.requests.size() > 10000) {
      err(c, rid, "INVALID_REQUEST", client);
      return;
    }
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
      return;
    }
    if (type.equals("ping")) {
      send(c, Map.of("type", "pong", "requestId", rid, "serverTime", Instant.now().toString()));
      return;
    }
    String room = (String) m.get("roomId"), sid = (String) m.get("sessionId");
    if (type.equals("unsubscribe")) {
      if (!Objects.equals(c.room, room) || !Objects.equals(c.sid, sid)) {
        err(c, rid, "NOT_SUBSCRIBED", null);
        return;
      }
      c.room = null;
      c.sid = null;
      send(c, Map.of("type", "unsubscribed", "requestId", rid, "roomId", room, "sessionId", sid));
      return;
    }
    State.Room r;
    try {
      r = state.room(room);
    } catch (ApiError e) {
      err(c, rid, "STALE_SESSION", client);
      return;
    }
    if (!sid.equals(r.sessionId()) || !r.status().equals("LIVE")) {
      err(c, rid, "STALE_SESSION", client);
      return;
    }
    if (type.equals("subscribe")) {
      if (c.room != null) {
        err(c, rid, "ALREADY_SUBSCRIBED", null);
        return;
      }
      c.room = room;
      c.sid = sid;
      send(c, Map.of("type", "subscribed", "requestId", rid, "roomId", room, "sessionId", sid));
      return;
    }
    if (c.token == null) {
      err(c, rid, "UNAUTHENTICATED", client);
      return;
    }
    if (!Objects.equals(c.room, room) || !Objects.equals(c.sid, sid)) {
      err(c, rid, "NOT_SUBSCRIBED", client);
      return;
    }
    if (state.muted(room, c.identity)) {
      err(c, rid, "MUTED", client);
      return;
    }
    String text = (String) m.get("text");
    if (text.isBlank() || text.codePointCount(0, text.length()) > length) {
      err(c, rid, "INVALID_MESSAGE", client);
      return;
    }
    long now = System.currentTimeMillis();
    Deque<Long> q = rates.computeIfAbsent(c.identity, k -> new ArrayDeque<>());
    while (!q.isEmpty() && q.peekFirst() <= now - 1000) q.removeFirst();
    if (q.size() >= limit) {
      err(c, rid, "RATE_LIMITED", client);
      return;
    }
    q.addLast(now);
    String mid = UUID.randomUUID().toString();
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
    var event =
        Map.<String, Object>of(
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
            Instant.now().toString());
    for (Conn other : new ArrayList<>(conns.values()))
      if (room.equals(other.room) && sid.equals(other.sid)) send(other, event);
  }

  synchronized int count(String room) {
    return (int)
        conns.values().stream()
            .filter(c -> room.equals(c.room))
            .map(c -> c.identity)
            .distinct()
            .count();
  }

  synchronized void closed(String room, String sid, String reason) {
    for (Conn c : new ArrayList<>(conns.values()))
      if (room.equals(c.room) && sid.equals(c.sid)) {
        c.room = null;
        c.sid = null;
        send(
            c,
            Map.of(
                "type",
                "room.closed",
                "eventId",
                UUID.randomUUID().toString(),
                "roomId",
                room,
                "sessionId",
                sid,
                "reason",
                reason));
      }
  }

  synchronized void giftDisplay(String room, String sid, Map<String, Object> event) {
    var current = state.room(room);
    if (!"LIVE".equals(current.status()) || !sid.equals(current.sessionId())) return;
    for (Conn c : new ArrayList<>(conns.values()))
      if (room.equals(c.room) && sid.equals(c.sid)) send(c, event);
  }

  synchronized void closeToken(String token) {
    for (Conn c : new ArrayList<>(conns.values()))
      if (token.equals(c.token)) {
        drop(c);
      }
  }

  @Scheduled(fixedDelay = 5000)
  synchronized void reap() {
    long now = System.currentTimeMillis();
    for (Conn c : new ArrayList<>(conns.values()))
      if (now - c.last > timeout * 1000L || (c.token != null && state.token(c.token) == null)) {
        drop(c);
      }
    rates.entrySet().removeIf(e -> e.getValue().isEmpty() || e.getValue().peekLast() < now - 1000);
  }
}
