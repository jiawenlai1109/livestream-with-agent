package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;

import java.net.*;
import java.security.Principal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.socket.*;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
class LiveStreamApplicationTest {
  @Autowired State state;
  @Autowired SocketHub hub;
  @Autowired Api api;
  final ObjectMapper json = new ObjectMapper();

  static class Wire implements WebSocketSession {
    final String id = UUID.randomUUID().toString();
    final Map<String, Object> attrs = new HashMap<>();
    final List<String> sent = Collections.synchronizedList(new ArrayList<>());
    boolean open = true;

    Wire(String token) {
      if (token != null) attrs.put("token", token);
      attrs.put("visitor", UUID.randomUUID().toString());
    }

    public String getId() {
      return id;
    }

    public URI getUri() {
      return URI.create("ws://localhost/ws/v1");
    }

    public HttpHeaders getHandshakeHeaders() {
      return new HttpHeaders();
    }

    public Map<String, Object> getAttributes() {
      return attrs;
    }

    public Principal getPrincipal() {
      return null;
    }

    public InetSocketAddress getLocalAddress() {
      return null;
    }

    public InetSocketAddress getRemoteAddress() {
      return null;
    }

    public String getAcceptedProtocol() {
      return null;
    }

    public void setTextMessageSizeLimit(int n) {}

    public int getTextMessageSizeLimit() {
      return 8192;
    }

    public void setBinaryMessageSizeLimit(int n) {}

    public int getBinaryMessageSizeLimit() {
      return 8192;
    }

    public List<WebSocketExtension> getExtensions() {
      return List.of();
    }

    public void sendMessage(WebSocketMessage<?> m) {
      sent.add((String) m.getPayload());
    }

    public boolean isOpen() {
      return open;
    }

    public void close() {
      open = false;
    }

    public void close(CloseStatus s) {
      open = false;
    }
  }

  void frame(Wire w, Map<String, String> f) throws Exception {
    int before = w.sent.size();
    hub.handleTextMessage(w, new TextMessage(json.writeValueAsString(f)));
    long until = System.currentTimeMillis() + 2000;
    while (w.sent.size() == before && System.currentTimeMillis() < until) Thread.sleep(2);
    Thread.sleep(10);
  }

  Map<?, ?> last(Wire w) {
    return json.readValue(w.sent.getLast(), Map.class);
  }

  Map<String, String> sub(String id, String room, String sid) {
    return Map.of("type", "subscribe", "requestId", id, "roomId", room, "sessionId", sid);
  }

  Map<String, String> chat(String id, String room, String sid, String text) {
    return Map.of(
        "type",
        "chat.send",
        "requestId",
        id,
        "clientMessageId",
        id,
        "roomId",
        room,
        "sessionId",
        sid,
        "text",
        text);
  }

  @Test
  void switchingClosingAuthorizationAndLimits() throws Exception {
    String h = state.id(),
        a = state.id(),
        b = state.id(),
        r1 = state.id(),
        r2 = state.id(),
        s1 = state.id(),
        s2 = state.id();
    state.db.update(
        "insert into accounts values (?,?,?,?)", h, "host_test", state.hash("password1"), "HOST");
    state.db.update(
        "insert into accounts values (?,?,?,?)",
        a,
        "alice_test",
        state.hash("password1"),
        "VIEWER");
    state.db.update(
        "insert into accounts values (?,?,?,?)", b, "bob_test", state.hash("password1"), "VIEWER");
    state.db.update("insert into rooms values (?,?,?,?,?,?)", r1, h, "one", null, "LIVE", s1);
    state.db.update("insert into rooms values (?,?,?,?,?,?)", r2, h, "two", null, "LIVE", s2);
    state.db.update(
        "insert into live_sessions values (?,?,?,?)",
        s1,
        r1,
        java.sql.Timestamp.from(Instant.now()),
        null);
    state.logins.put("a", new State.Login(state.user("alice_test"), Instant.now().plusSeconds(60)));
    state.logins.put("b", new State.Login(state.user("bob_test"), Instant.now().plusSeconds(60)));
    state.logins.put("h", new State.Login(state.user("host_test"), Instant.now().plusSeconds(60)));
    Wire wa = new Wire("a"), wb = new Wire("b"), anon = new Wire(null);
    hub.afterConnectionEstablished(wa);
    hub.afterConnectionEstablished(wb);
    hub.afterConnectionEstablished(anon);
    frame(wa, sub("1", r1, s1));
    frame(wb, sub("1", r1, s1));
    frame(anon, sub("1", r1, s1));
    assertEquals(3, hub.count(r1));
    frame(anon, chat("2", r1, s1, "hi"));
    assertEquals("UNAUTHENTICATED", last(anon).get("code"));
    frame(wa, chat("2", r1, s1, "hello"));
    assertEquals("chat.message", last(wb).get("type"));
    frame(wa, Map.of("type", "unsubscribe", "requestId", "3", "roomId", r1, "sessionId", s1));
    frame(wa, sub("4", r2, s2));
    int before = wa.sent.size();
    frame(wb, chat("2", r1, s1, "next"));
    assertEquals(before, wa.sent.size());
    frame(wb, chat("3", r1, s1, "longer"));
    assertEquals("INVALID_MESSAGE", last(wb).get("code"));
    frame(wb, chat("4", r1, s1, "one"));
    frame(wb, chat("5", r1, s1, "two"));
    assertEquals("RATE_LIMITED", last(wb).get("code"));
    Thread.sleep(1100);
    frame(wb, chat("6", r1, s1, "ok"));
    assertEquals("chat.message", last(wb).get("type"));
    state.db.update(
        "insert into mutes values (?,?,?,?)",
        r1,
        b,
        java.sql.Timestamp.from(Instant.now().plusSeconds(60)),
        "test");
    frame(wb, chat("7", r1, s1, "no"));
    assertEquals("MUTED", last(wb).get("code"));
    var req = new MockHttpServletRequest();
    req.setCookies(new jakarta.servlet.http.Cookie("LS_SESSION", "b"));
    assertThrows(ApiError.class, () -> api.stop(r1, s1, req));
    req.setCookies(new jakarta.servlet.http.Cookie("LS_SESSION", "h"));
    api.stop(r1, s1, req);
    Thread.sleep(30);
    assertEquals("room.closed", last(wb).get("type"));
    frame(wb, chat("8", r1, s1, "old"));
    assertEquals("STALE_SESSION", last(wb).get("code"));
    hub.afterConnectionClosed(wa, CloseStatus.NORMAL);
    hub.afterConnectionClosed(wb, CloseStatus.NORMAL);
    hub.afterConnectionClosed(anon, CloseStatus.NORMAL);
    assertEquals(0, hub.count(r1));
  }

  @Test
  void blockedClientDoesNotBlockOthers() throws Exception {
    int previous = hub.queueCapacity;
    hub.queueCapacity = 1;
    var entered = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    Wire blocked =
        new Wire(null) {
          @Override
          public void sendMessage(WebSocketMessage<?> message) {
            entered.countDown();
            try {
              release.await();
            } catch (InterruptedException ignored) {
              Thread.currentThread().interrupt();
            }
          }
        };
    Wire healthy = new Wire(null);
    try {
      hub.afterConnectionEstablished(blocked);
      hub.afterConnectionEstablished(healthy);
      hub.handleTextMessage(blocked, new TextMessage("{\"type\":\"ping\",\"requestId\":\"1\"}"));
      assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
      hub.handleTextMessage(blocked, new TextMessage("{\"type\":\"ping\",\"requestId\":\"2\"}"));
      hub.handleTextMessage(blocked, new TextMessage("{\"type\":\"ping\",\"requestId\":\"3\"}"));
      frame(healthy, Map.of("type", "ping", "requestId", "healthy"));
      assertEquals("pong", last(healthy).get("type"));
      assertFalse(hub.conns.containsKey(blocked.id));
    } finally {
      release.countDown();
      hub.afterConnectionClosed(blocked, CloseStatus.NORMAL);
      hub.afterConnectionClosed(healthy, CloseStatus.NORMAL);
      hub.queueCapacity = previous;
    }
  }

  @Test
  void concurrentStartHasOneWinner() throws Exception {
    String host = state.id(), room = state.id();
    state.db.update(
        "insert into accounts values (?,?,?,?)",
        host,
        "race_host",
        state.hash("password1"),
        "HOST");
    state.db.update(
        "insert into rooms values (?,?,?,?,?,?)", room, host, "race", null, "OFFLINE", null);
    state.logins.put(
        "race", new State.Login(state.user("race_host"), Instant.now().plusSeconds(60)));
    var gate = new java.util.concurrent.CountDownLatch(1);
    var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      java.util.concurrent.Callable<Boolean> action =
          () -> {
            gate.await();
            var req = new MockHttpServletRequest();
            req.setCookies(new jakarta.servlet.http.Cookie("LS_SESSION", "race"));
            try {
              api.start(room, Map.of(), req);
              return true;
            } catch (ApiError e) {
              assertEquals(409, e.status);
              return false;
            }
          };
      var first = pool.submit(action);
      var second = pool.submit(action);
      gate.countDown();
      assertNotEquals(first.get(), second.get());
      assertEquals(
          1,
          state.db.queryForObject(
              "select count(*) from live_sessions where room_id=?", Integer.class, room));
    } finally {
      pool.shutdownNow();
    }
  }
}
