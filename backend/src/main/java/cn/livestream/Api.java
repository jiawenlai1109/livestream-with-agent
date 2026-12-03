package cn.livestream;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;

@Service
class State {
  final JdbcTemplate db;
  final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();

  @Value("${ls.playback-base}")
  String playbackBase;

  State(JdbcTemplate db) {
    this.db = db;
  }

  record User(String userId, String username, String role) {
    public List<String> roles() {
      return role.equals("VIEWER") ? List.of("VIEWER") : List.of("VIEWER", role);
    }

    public Map<String, Object> json() {
      return Map.of("userId", userId, "username", username, "roles", roles());
    }
  }

  record Room(
      String roomId,
      String hostId,
      String title,
      String coverUrl,
      String status,
      String sessionId) {
    Map<String, Object> json() {
      var m = new LinkedHashMap<String, Object>();
      m.put("roomId", roomId);
      m.put("hostId", hostId);
      m.put("title", title);
      m.put("coverUrl", coverUrl);
      m.put("status", status);
      return m;
    }
  }

  String id() {
    return UUID.randomUUID().toString();
  }

  String digest(String password) {
    try {
      return Base64.getEncoder()
          .encodeToString(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(password.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  String hash(String password) {
    return passwords.encode(digest(password));
  }

  User user(String name) {
    return db
        .query(
            "select id,username,role_name from accounts where username=?",
            (rs, n) -> new User(rs.getString(1), rs.getString(2), rs.getString(3)),
            name)
        .stream()
        .findFirst()
        .orElse(null);
  }

  record Session(User user, Instant expires) {}

  User lockAccount(String id) {
    return db.query("select id,username,role_name from accounts where id=? for update",
        (rs, n) -> new User(rs.getString(1), rs.getString(2), rs.getString(3)), id)
        .stream().findFirst().orElseThrow(() -> new ApiError(404, "NOT_FOUND"));
  }

  boolean blocked(String id) {
    return !db.queryForList("select user_id from account_blocks where user_id=?", String.class, id).isEmpty();
  }

  Session session(String token) {
    if (token == null || token.isBlank() || token.length() > 128) return null;
    return db.query("select a.id,a.username,a.role_name,s.expires_at from account_sessions s join accounts a"
            + " on a.id=s.user_id where s.token_hash=? and s.expires_at>?"
            + " and not exists(select 1 from account_blocks b where b.user_id=a.id)",
        (rs, n) -> new Session(new User(rs.getString(1), rs.getString(2), rs.getString(3)), rs.getTimestamp(4).toInstant()),
        TradeService.keyHash(token), java.sql.Timestamp.from(Instant.now())).stream().findFirst().orElse(null);
  }

  User token(String token) {
    Session current = session(token);
    return current == null ? null : current.user();
  }

  void remember(String token, User user, Instant expires) {
    db.update("insert into account_sessions(token_hash,user_id,expires_at) values (?,?,?)",
        TradeService.keyHash(token), user.userId(), java.sql.Timestamp.from(expires));
  }

  void revoke(String token) {
    db.update("delete from account_sessions where token_hash=?", TradeService.keyHash(token));
  }

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 3600000, initialDelay = 3600000)
  void pruneSessions() {
    db.update("delete from account_sessions where expires_at<=?", java.sql.Timestamp.from(Instant.now()));
  }

  String cookie(HttpServletRequest req) {
    if (req.getCookies() != null)
      for (var c : req.getCookies()) if (c.getName().equals("LS_SESSION")) return c.getValue();
    return null;
  }

  User require(HttpServletRequest r) {
    var u = token(cookie(r));
    if (u == null) throw new ApiError(401, "UNAUTHENTICATED");
    return u;
  }

  Room room(String id) {
    return room(id, false);
  }

  Room lockRoom(String id) {
    return room(id, true);
  }

  private Room room(String id, boolean lock) {
    return db
        .query(
            "select id,host_id,title,cover_url,status,session_id from rooms where id=?"
                + (lock ? " for update" : ""),
            (rs, n) ->
                new Room(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getString(6)),
            id)
        .stream()
        .findFirst()
        .orElseThrow(() -> new ApiError(404, "NOT_FOUND"));
  }

  void owner(User u, Room r) {
    if (!u.userId().equals(r.hostId()) || !List.of("HOST", "ADMIN").contains(u.role()))
      throw new ApiError(403, "FORBIDDEN");
  }

  void moderator(User u, Room r) {
    if (!(u.userId().equals(r.hostId()) && "HOST".equals(u.role()))
        && !List.of("OPERATOR", "ADMIN").contains(u.role()))
      throw new ApiError(403, "FORBIDDEN");
  }

  void operator(User u) {
    if (!List.of("OPERATOR", "ADMIN").contains(u.role())) throw new ApiError(403, "FORBIDDEN");
  }

  void audit(User u, String room, String target, String action, String reason) {
    db.update(
        "insert into moderation_audit values (?,?,?,?,?,?,?)",
        id(),
        u.userId(),
        room,
        target,
        action,
        reason,
        java.sql.Timestamp.from(Instant.now()));
  }

  boolean muted(String room, String user) {
    return !db.query(
            "select user_id from mutes where room_id=? and user_id=? and until_at>?",
            (rs, n) -> rs.getString(1),
            room,
            user,
            java.sql.Timestamp.from(Instant.now()))
        .isEmpty();
  }

  void lockModerationRoom(String room) {
    db.queryForObject("select id from rooms where id=? for update", String.class, room);
  }

  Instant putMute(User actor, String room, String user, Instant until, String reason, boolean keepLonger) {
    lockModerationRoom(room);
    if (keepLonger) {
      var previous = db.query("select until_at from mutes where room_id=? and user_id=? for update",
          (rs, ignored) -> rs.getTimestamp(1).toInstant(), room, user);
      if (!previous.isEmpty() && previous.getFirst().isAfter(until)) until = previous.getFirst();
    }
    db.update("delete from mutes where room_id=? and user_id=?", room, user);
    db.update("insert into mutes values (?,?,?,?)", room, user, java.sql.Timestamp.from(until), reason);
    audit(actor, room, user, "MUTE", reason);
    return until;
  }
}

class ApiError extends RuntimeException {
  final int status;
  final String code;

  ApiError(int status, String code) {
    super(code);
    this.status = status;
    this.code = code;
  }
}

@RestControllerAdvice
class Errors {
  @ExceptionHandler(ApiError.class)
  ResponseEntity<?> api(ApiError e) {
    return ResponseEntity.status(e.status)
        .body(Map.of("code", e.code, "message", e.code, "requestId", UUID.randomUUID().toString()));
  }

  @ExceptionHandler({
    org.springframework.http.converter.HttpMessageNotReadableException.class,
    IllegalArgumentException.class,
    java.time.DateTimeException.class
  })
  ResponseEntity<?> bad(Exception e) {
    return api(new ApiError(400, "INVALID_REQUEST"));
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<?> other(Exception e) {
    return api(new ApiError(500, "INTERNAL_ERROR"));
  }
}

@Component
class OriginFilter extends OncePerRequestFilter {
  @Value("${ls.origin}")
  String origin;

  final State state;
  final Map<String, Deque<Long>> authAttempts = new HashMap<>();

  synchronized boolean allowAuth(String remote) {
    long now = System.currentTimeMillis();
    authAttempts
        .entrySet()
        .removeIf(e -> e.getValue().isEmpty() || e.getValue().peekLast() < now - 60000);
    Deque<Long> times = authAttempts.computeIfAbsent(remote, ignored -> new ArrayDeque<>());
    while (!times.isEmpty() && times.peekFirst() < now - 60000) times.removeFirst();
    if (times.size() >= 60) return false;
    times.addLast(now);
    return true;
  }

  OriginFilter(State state) {
    this.state = state;
  }

  protected void doFilterInternal(
      HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws ServletException, IOException {
    if (req.getRequestURI().startsWith("/api/")
        && !List.of("GET", "HEAD", "OPTIONS").contains(req.getMethod())
        && !(req.getMethod().equals("POST")
            && req.getRequestURI().equals("/api/v1/payments/simulated/notifications"))) {
      if (!origin.equals(req.getHeader("Origin"))) {
        res.setStatus(403);
        res.setContentType("application/json");
        res.getWriter()
            .write(
                "{\"code\":\"FORBIDDEN\",\"message\":\"Forbidden\",\"requestId\":\""
                    + UUID.randomUUID()
                    + "\"}");
        return;
      }
      if (state.cookie(req) != null && state.token(state.cookie(req)) == null) {
        res.setStatus(401);
        res.setContentType("application/json");
        res.getWriter()
            .write(
                "{\"code\":\"UNAUTHENTICATED\",\"message\":\"Unauthenticated\",\"requestId\":\""
                    + UUID.randomUUID()
                    + "\"}");
        return;
      }
    }
    if (req.getMethod().equals("POST")
        && (req.getRequestURI().equals("/api/v1/auth/login")
            || req.getRequestURI().equals("/api/v1/auth/register"))
        && !allowAuth(req.getRemoteAddr())) {
      res.setStatus(429);
      res.setContentType("application/json");
      res.getWriter()
          .write(
              "{\"code\":\"RATE_LIMITED\",\"message\":\"Rate limited\",\"requestId\":\""
                  + UUID.randomUUID()
                  + "\"}");
      return;
    }
    chain.doFilter(req, res);
  }
}

@RestController
@RequestMapping("/api/v1")
class Api {
  final State s;
  final SocketHub hub;
  final CouponService coupons;
  final org.springframework.transaction.support.TransactionTemplate tx;

  @Value("${ls.cookie-secure}")
  boolean secure;

  Api(
      State s,
      SocketHub hub,
      CouponService coupons,
      org.springframework.transaction.support.TransactionTemplate tx) {
    this.s = s;
    this.hub = hub;
    this.coupons = coupons;
    this.tx = tx;
  }

  void fields(Map<String, Object> m, String... keys) {
    if (m == null || !m.keySet().equals(Set.of(keys))) throw new ApiError(400, "INVALID_REQUEST");
  }

  String str(Map<String, Object> m, String k, int min, int max) {
    Object v = m.get(k);
    if (!(v instanceof String t)
        || t.codePointCount(0, t.length()) < min
        || t.codePointCount(0, t.length()) > max
        || t.isBlank()) throw new ApiError(400, "INVALID_REQUEST");
    return t;
  }

  void cookie(HttpServletResponse r, String token) {
    r.addHeader(
        "Set-Cookie",
        "LS_SESSION="
            + token
            + "; Path=/; HttpOnly; "
            + (secure ? "Secure; " : "")
            + "SameSite=Lax"
            + (token.isEmpty() ? "; Max-Age=0" : ""));
  }

  Map<String, Object> login(State.User u, HttpServletResponse r) {
    String token = UUID.randomUUID() + "-" + UUID.randomUUID();
    var current = tx.execute(ignored -> {
      var account = s.lockAccount(u.userId());
      if (s.blocked(account.userId())) throw new ApiError(403, "ACCOUNT_DISABLED");
      s.remember(token, account, Instant.now().plus(Duration.ofHours(24)));
      return account;
    });
    cookie(r, token);
    return current.json();
  }

  @PostMapping("/auth/register")
  ResponseEntity<?> register(@RequestBody Map<String, Object> b, HttpServletResponse r) {
    fields(b, "username", "password");
    String name = str(b, "username", 3, 32), pass = str(b, "password", 8, 128);
    try {
      String id = s.id();
      String hash = s.hash(pass);
      tx.executeWithoutResult(
          t -> {
            s.db.update("insert into accounts values (?,?,?,?)", id, name, hash, "VIEWER");
            coupons.welcome(id);
          });
    } catch (DuplicateKeyException e) {
      throw new ApiError(409, "STATE_CONFLICT");
    }
    return ResponseEntity.status(201).body(login(s.user(name), r));
  }

  @PostMapping("/auth/login")
  Object auth(@RequestBody Map<String, Object> b, HttpServletResponse r) {
    fields(b, "username", "password");
    String name = str(b, "username", 3, 32), pass = str(b, "password", 8, 128);
    var u = s.user(name);
    if (u == null
        || !s.passwords.matches(
            s.digest(pass),
            s.db.queryForObject(
                "select password_hash from accounts where id=?", String.class, u.userId())))
      throw new ApiError(401, "UNAUTHENTICATED");
    return login(u, r);
  }

  @GetMapping("/auth/session")
  Object session(HttpServletRequest q, HttpServletResponse r) {
    var u = s.token(s.cookie(q));
    if (u == null) {
      cookie(r, "");
      throw new ApiError(401, "UNAUTHENTICATED");
    }
    return u.json();
  }

  @DeleteMapping("/auth/session")
  ResponseEntity<?> logout(HttpServletRequest q, HttpServletResponse r) {
    s.require(q);
    String token = s.cookie(q);
    s.revoke(token);
    hub.closeToken(token);
    cookie(r, "");
    return ResponseEntity.noContent().build();
  }

  void roomInput(Map<String, Object> b) {
    fields(b, "title", "coverUrl");
    str(b, "title", 1, 100);
    if (b.get("coverUrl") != null) {
      String url = str(b, "coverUrl", 1, 2048);
      if (!java.net.URI.create(url).isAbsolute()) throw new ApiError(400, "INVALID_REQUEST");
    }
  }

  @PostMapping("/rooms")
  ResponseEntity<?> create(@RequestBody Map<String, Object> b, HttpServletRequest q) {
    var u = s.require(q);
    if (!u.role().equals("HOST") && !u.role().equals("ADMIN")) throw new ApiError(403, "FORBIDDEN");
    roomInput(b);
    String id = s.id();
    s.db.update(
        "insert into rooms values (?,?,?,?,?,?)",
        id,
        u.userId(),
        b.get("title"),
        b.get("coverUrl"),
        "OFFLINE",
        null);
    return ResponseEntity.status(201).body(s.room(id).json());
  }

  @GetMapping("/rooms/{id}")
  Object snapshot(@PathVariable String id) {
    var room = s.room(id);
    var m = new LinkedHashMap<String, Object>();
    m.put("room", room.json());
    m.put("sessionId", room.sessionId());
    m.put("playbackUrl", room.sessionId() == null ? null : s.playbackBase + id + ".m3u8");
    m.put("onlineCount", hub.count(id));
    m.put("asOf", Instant.now().toString());
    return m;
  }

  @PatchMapping("/rooms/{id}")
  Object update(@PathVariable String id, @RequestBody Map<String, Object> b, HttpServletRequest q) {
    var r = s.room(id);
    s.owner(s.require(q), r);
    roomInput(b);
    s.db.update(
        "update rooms set title=?,cover_url=? where id=?", b.get("title"), b.get("coverUrl"), id);
    return s.room(id).json();
  }

  @PostMapping("/rooms/{id}/live-sessions")
  ResponseEntity<?> start(
      @PathVariable String id, @RequestBody Map<String, Object> b, HttpServletRequest q) {
    fields(b);
    var u = s.require(q);
    String sid = s.id();
    Object result = tx.execute(t -> {
      var r = s.lockRoom(id);
      s.owner(u, r);
      if (!r.status().equals("OFFLINE")) throw new ApiError(409, "STATE_CONFLICT");
      s.db.update(
          "insert into live_sessions(id,room_id,started_at,ended_at) values (?,?,?,?)",
          sid, id, java.sql.Timestamp.from(Instant.now()), null);
      s.db.update("update rooms set status='LIVE',session_id=? where id=?", sid, id);
      return snapshot(id);
    });
    return ResponseEntity.status(201).body(result);
  }

  @DeleteMapping("/rooms/{id}/live-sessions/{sid}")
  ResponseEntity<?> stop(
      @PathVariable String id, @PathVariable String sid, HttpServletRequest q) {
    var u = s.require(q);
    tx.executeWithoutResult(t -> {
      var r = s.lockRoom(id);
      s.owner(u, r);
      if (!sid.equals(r.sessionId())) throw new ApiError(409, "STATE_CONFLICT");
      endLocked(r, "OFFLINE");
    });
    hub.closed(id, sid, "STOPPED");
    return ResponseEntity.noContent().build();
  }

  void endLocked(State.Room r, String status) {
    s.db.update("update rooms set status=?,session_id=null where id=?", status, r.roomId());
    if (r.sessionId() != null)
      s.db.update("update live_sessions set ended_at=? where id=? and room_id=? and ended_at is null",
          java.sql.Timestamp.from(Instant.now()), r.sessionId(), r.roomId());
  }

  @ResponseStatus(HttpStatus.CREATED)
  @PostMapping("/rooms/{id}/mutes")
  synchronized Object mute(
      @PathVariable String id, @RequestBody Map<String, Object> b, HttpServletRequest q) {
    var u = s.require(q);
    s.moderator(u, s.room(id));
    fields(b, "userId", "until", "reason");
    String target = str(b, "userId", 1, 36), reason = str(b, "reason", 1, 200);
    Instant until = Instant.parse(str(b, "until", 1, 64));
    if (!until.isAfter(Instant.now())) throw new ApiError(400, "INVALID_REQUEST");
    if (s.db.queryForObject("select count(*) from accounts where id=?", Integer.class, target) == 0)
      throw new ApiError(404, "NOT_FOUND");
    tx.executeWithoutResult(t -> s.putMute(u, id, target, until, reason, false));
    return Map.of("roomId", id, "userId", target, "until", until.toString());
  }

  @DeleteMapping("/rooms/{id}/mutes/{target}")
  synchronized ResponseEntity<?> unmute(
      @PathVariable String id, @PathVariable String target, HttpServletRequest q) {
    var u = s.require(q);
    s.moderator(u, s.room(id));
    tx.executeWithoutResult(
        t -> {
          s.lockModerationRoom(id);
          s.db.update("delete from mutes where room_id=? and user_id=?", id, target);
          s.audit(u, id, target, "UNMUTE", null);
        });
    return ResponseEntity.noContent().build();
  }

  @PutMapping("/rooms/{id}/suspension")
  ResponseEntity<?> suspend(
      @PathVariable String id, @RequestBody Map<String, Object> b, HttpServletRequest q) {
    var u = s.require(q);
    s.operator(u);
    fields(b, "reason");
    String reason = str(b, "reason", 1, 200);
    String sid = tx.execute(t -> {
      var r = s.lockRoom(id);
      if (r.status().equals("SUSPENDED")) throw new ApiError(409, "STATE_CONFLICT");
      endLocked(r, "SUSPENDED");
      s.audit(u, id, null, "SUSPEND", reason);
      return r.sessionId();
    });
    if (sid != null) hub.closed(id, sid, "SUSPENDED");
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/rooms/{id}/suspension")
  ResponseEntity<?> unsuspend(@PathVariable String id, HttpServletRequest q) {
    var u = s.require(q);
    s.operator(u);
    tx.executeWithoutResult(t -> {
      var r = s.lockRoom(id);
      if (!r.status().equals("SUSPENDED")) throw new ApiError(409, "STATE_CONFLICT");
      s.db.update("update rooms set status='OFFLINE' where id=?", id);
      s.audit(u, id, null, "UNSUSPEND", null);
    });
    return ResponseEntity.noContent().build();
  }
}
