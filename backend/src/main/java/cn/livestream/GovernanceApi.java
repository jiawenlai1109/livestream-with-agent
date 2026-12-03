package cn.livestream;

import jakarta.servlet.http.HttpServletRequest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
class GovernanceApi {
  private static final int PAGE_SIZE = 20;
  private static final Set<String> ROLES = Set.of("VIEWER", "HOST", "OPERATOR", "ADMIN");
  private static final Set<String> ACCESS_STATES = Set.of("ACTIVE", "DISABLED");
  private static final Set<String> REPORT_STATES = Set.of("OPEN", "DISMISSED", "MUTED");
  private static final Set<String> REPORT_CATEGORIES = Set.of("ABUSE", "SPAM", "OTHER");
  private static final String ACCOUNT_FIELDS = "select a.id,a.username,a.role_name,case when b.user_id is null"
      + " then 'ACTIVE' else 'DISABLED' end status from accounts a left join account_blocks b on a.id=b.user_id";
  private static final String GIFT_FIELDS = "select id,name,icon_url,unit_coins,price_version,available from gift_catalog";
  private static final String REPORT_FIELDS = "select c.*,r.title room_title,a.username sender_name,"
      + "(select count(*) from chat_reports p where p.message_id=c.message_id) report_count"
      + " from chat_report_cases c join rooms r on c.room_id=r.id join accounts a on c.sender_id=a.id";

  private final State state;
  private final SocketHub sockets;
  private final OperationsAudit audit;
  private final ChatReportProof proof;
  private final TransactionTemplate tx;

  GovernanceApi(State state, SocketHub sockets, OperationsAudit audit, ChatReportProof proof, TransactionTemplate tx) {
    this.state = state;
    this.sockets = sockets;
    this.audit = audit;
    this.proof = proof;
    this.tx = tx;
  }

  @GetMapping("/ops/accounts")
  Object accounts(HttpServletRequest request, @RequestParam(defaultValue = "") String search,
      @RequestParam(defaultValue = "") String role, @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "0") int offset) {
    admin(state.require(request));
    checkFilter(role, ROLES);
    checkFilter(status, ACCESS_STATES);
    return page(ACCOUNT_FIELDS + " where (lower(a.username) like ? escape '!' or a.id=?)"
            + " and (?='' or a.role_name=?) and (?='' or (case when b.user_id is null then 'ACTIVE' else 'DISABLED' end)=?)"
            + " order by a.username,a.id", offset, pattern(search), search.strip(), role, role, status, status);
  }

  @PatchMapping("/ops/accounts/{id}")
  Object changeAccount(HttpServletRequest request, @PathVariable String id, @RequestBody Map<String, Object> body) {
    var actor = state.require(request);
    admin(actor);
    identifier(id);
    fields(body, "role", "status", "expectedRole", "expectedStatus", "reason");
    String role = choice(body, "role", ROLES), status = choice(body, "status", ACCESS_STATES);
    String expectedRole = choice(body, "expectedRole", ROLES), expectedStatus = choice(body, "expectedStatus", ACCESS_STATES);
    String reason = text(body, "reason", 200);
    if (actor.userId().equals(id)) throw new ApiError(409, "CANNOT_CHANGE_OWN_ACCOUNT");
    List<String> revoked = new ArrayList<>();
    var changed = tx.execute(ignored -> {
      state.db.queryForObject("select job_name from ops_job_locks where job_name='ACCOUNT_MANAGEMENT' for update", String.class);
      admin(state.require(request));
      var target = state.lockAccount(id);
      boolean blocked = state.blocked(id);
      String currentStatus = blocked ? "DISABLED" : "ACTIVE";
      if (!target.role().equals(expectedRole) || !currentStatus.equals(expectedStatus))
        throw new ApiError(409, "ACCOUNT_CHANGED");
      if (role.equals(target.role()) && status.equals(currentStatus)) return accountRow(id);
      if (!role.equals(target.role())) state.db.update("update accounts set role_name=? where id=?", role, id);
      if (blocked && "ACTIVE".equals(status)) state.db.update("delete from account_blocks where user_id=?", id);
      if (!blocked && "DISABLED".equals(status)) state.db.update(
          "insert into account_blocks(user_id,blocked_at) values (?,?)", id, Timestamp.from(Instant.now()));
      revoked.addAll(state.db.queryForList("select token_hash from account_sessions where user_id=?", String.class, id));
      state.db.update("delete from account_sessions where user_id=?", id);
      audit.add(actor, "ACCOUNT_ACCESS", id, reason, role + "/" + status);
      return accountRow(id);
    });
    revoked.forEach(sockets::closeTokenHash);
    return changed;
  }

  @PostMapping("/rooms/{roomId}/chat-reports")
  Object report(HttpServletRequest request, @PathVariable String roomId, @RequestBody Map<String, Object> body) {
    var reporter = state.require(request);
    identifier(roomId);
    fields(body, "messageId", "sessionId", "senderId", "text", "sentAt", "proof", "category", "detail");
    String messageId = identifier(text(body, "messageId", 36));
    String sender = identifier(text(body, "senderId", 36));
    String session = identifier(text(body, "sessionId", 36));
    String category = choice(body, "category", REPORT_CATEGORIES);
    String detail = optionalText(body.get("detail"), 200);
    if (reporter.userId().equals(sender)) throw new ApiError(400, "CANNOT_REPORT_OWN_MESSAGE");
    if (!(body.get("text") instanceof String content) || content.isBlank() || content.length() > 8192)
      throw new ApiError(400, "INVALID_REQUEST");
    var message = new ChatReportProof.Message(messageId, roomId, session, sender, content, text(body, "sentAt", 40));
    var sentAt = proof.verify(message, text(body, "proof", 43));
    return tx.execute(ignored -> {
      Timestamp now = Timestamp.from(Instant.now());
      state.db.update("insert into chat_report_cases(message_id,room_id,session_id,sender_id,message_text,sent_at,status,created_at)"
              + " values (?,?,?,?,?,?,'OPEN',?) on duplicate key update message_id=message_id",
          messageId, roomId, session, sender, content, Timestamp.from(sentAt), now);
      var current = state.db.queryForObject("select status from chat_report_cases where message_id=? for update", String.class, messageId);
      if ("OPEN".equals(current)) state.db.update(
          "insert into chat_reports(message_id,reporter_id,category,detail,created_at) values (?,?,?,?,?)"
              + " on duplicate key update reporter_id=reporter_id", messageId, reporter.userId(), category, detail, now);
      return Map.of("messageId", messageId, "status", current);
    });
  }

  @GetMapping("/ops/chat-reports")
  Object reports(HttpServletRequest request, @RequestParam(defaultValue = "OPEN") String status,
      @RequestParam(defaultValue = "0") int offset) {
    operator(request);
    checkFilter(status, REPORT_STATES);
    return page(REPORT_FIELDS + " where (?='' or c.status=?) order by c.created_at desc,c.message_id", offset, status, status);
  }

  @GetMapping("/ops/chat-reports/{id}")
  Object reportDetails(HttpServletRequest request, @PathVariable String id, @RequestParam(defaultValue = "0") int offset) {
    operator(request);
    identifier(id);
    return Map.of("case", one(REPORT_FIELDS + " where c.message_id=?", id),
        "reports", page("select p.category,p.detail,p.created_at,a.username reporter_name from chat_reports p"
            + " join accounts a on p.reporter_id=a.id where message_id=? order by p.created_at,p.reporter_id", offset, id));
  }

  @PostMapping("/ops/chat-reports/{id}/review")
  Object review(HttpServletRequest request, @PathVariable String id, @RequestBody Map<String, Object> body) {
    var actor = operator(request);
    identifier(id);
    fields(body, "action", "reason", "durationMinutes");
    String action = choice(body, "action", Set.of("DISMISS", "MUTE")), reason = text(body, "reason", 200);
    int minutes = integer(body, "durationMinutes", 0, 10080);
    boolean mute = "MUTE".equals(action);
    if (mute == (minutes == 0)) throw new ApiError(400, "INVALID_REQUEST");
    return tx.execute(ignored -> {
      var report = one("select room_id,sender_id,status from chat_report_cases where message_id=? for update", id);
      if (!"OPEN".equals(report.get("status"))) throw new ApiError(409, "REPORT_ALREADY_REVIEWED");
      Instant now = Instant.now();
      Instant until = mute ? state.putMute(actor, (String) report.get("room_id"), (String) report.get("sender_id"),
          now.plusSeconds(minutes * 60L), reason, true) : null;
      String result = mute ? "MUTED" : "DISMISSED";
      state.db.update("update chat_report_cases set status=?,reviewed_by=?,review_reason=?,reviewed_at=?,mute_until=? where message_id=?",
          result, actor.userId(), reason, Timestamp.from(now), until == null ? null : Timestamp.from(until), id);
      audit.add(actor, "CHAT_REPORT_REVIEW", id, reason, result);
      return one(REPORT_FIELDS + " where c.message_id=?", id);
    });
  }

  @GetMapping("/ops/gifts")
  Object gifts(HttpServletRequest request, @RequestParam(defaultValue = "") String search,
      @RequestParam(defaultValue = "") String status, @RequestParam(defaultValue = "0") int offset) {
    operator(request);
    checkFilter(status, Set.of("ONLINE", "OFFLINE"));
    return page(GIFT_FIELDS + " where (lower(name) like ? escape '!' or id=?)"
        + " and (?='' or available=?) order by name,id", offset, pattern(search), search.strip(), status, "ONLINE".equals(status));
  }

  @ResponseStatus(HttpStatus.CREATED)
  @PostMapping("/ops/gifts")
  Object createGift(HttpServletRequest request, @RequestBody Map<String, Object> body) {
    var actor = operator(request);
    fields(body, "name", "unitCoins", "reason");
    String name = text(body, "name", 100), reason = text(body, "reason", 200);
    int price = integer(body, "unitCoins", 1, 1_000_000);
    String id = state.id();
    return tx.execute(ignored -> {
      state.db.update("insert into gift_catalog(id,name,icon_url,unit_coins,price_version,available) values (?,?,null,?,?,false)",
          id, name, price, state.id());
      audit.add(actor, "GIFT_CATALOG_CREATE", id, reason, "OFFLINE/" + price);
      return one(GIFT_FIELDS + " where id=?", id);
    });
  }

  @PatchMapping("/ops/gifts/{id}")
  Object changeGift(HttpServletRequest request, @PathVariable String id, @RequestBody Map<String, Object> body) {
    var actor = operator(request);
    identifier(id);
    fields(body, "name", "unitCoins", "available", "expectedVersion", "reason");
    String name = text(body, "name", 100), reason = text(body, "reason", 200);
    int price = integer(body, "unitCoins", 1, 1_000_000);
    String expected = text(body, "expectedVersion", 36);
    if (!(body.get("available") instanceof Boolean available)) throw new ApiError(400, "INVALID_REQUEST");
    return tx.execute(ignored -> {
      var current = one(GIFT_FIELDS + " where id=? for update", id);
      if (!expected.equals(current.get("price_version"))) throw new ApiError(409, "GIFT_VERSION_CHANGED");
      if (name.equals(current.get("name")) && price == ((Number) current.get("unit_coins")).longValue()
          && available.equals(current.get("available"))) return current;
      state.db.update("update gift_catalog set name=?,unit_coins=?,price_version=?,available=? where id=?",
          name, price, state.id(), available, id);
      audit.add(actor, "GIFT_CATALOG_UPDATE", id, reason, (available ? "ONLINE/" : "OFFLINE/") + price);
      return one(GIFT_FIELDS + " where id=?", id);
    });
  }

  private Map<String, Object> accountRow(String id) {
    return one(ACCOUNT_FIELDS + " where a.id=?", id);
  }

  private State.User operator(HttpServletRequest request) {
    var actor = state.require(request);
    state.operator(actor);
    return actor;
  }

  private void admin(State.User actor) {
    if (!"ADMIN".equals(actor.role())) throw new ApiError(403, "FORBIDDEN");
  }

  private Map<String, Object> one(String sql, Object... args) {
    return state.db.queryForList(sql, args).stream().findFirst().map(audit::view)
        .orElseThrow(() -> new ApiError(404, "NOT_FOUND"));
  }

  private Map<String, Object> page(String sql, int offset, Object... args) {
    if (offset < 0 || offset > 100_000) throw new ApiError(400, "INVALID_REQUEST");
    var params = new ArrayList<>(List.of(args));
    params.add(PAGE_SIZE + 1);
    params.add(offset);
    var rows = state.db.queryForList(sql + " limit ? offset ?", params.toArray());
    return Map.of("items", rows.stream().limit(PAGE_SIZE).map(audit::view).toList(),
        "offset", offset, "hasMore", rows.size() > PAGE_SIZE);
  }

  private static String pattern(String search) {
    return "%" + optionalText(search, 80).toLowerCase(Locale.ROOT)
        .replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
  }

  private static void fields(Map<String, Object> body, String... keys) {
    if (body == null || !body.keySet().equals(Set.of(keys))) throw new ApiError(400, "INVALID_REQUEST");
  }

  private static String text(Map<String, Object> body, String key, int max) {
    String value = optionalText(body.get(key), max);
    if (value.isEmpty()) throw new ApiError(400, "INVALID_REQUEST");
    return value;
  }

  private static String optionalText(Object input, int max) {
    if (!(input instanceof String value) || value.length() > max) throw new ApiError(400, "INVALID_REQUEST");
    return value.strip();
  }

  private static String identifier(String id) {
    if (!id.matches("[A-Za-z0-9_-]{1,36}")) throw new ApiError(400, "INVALID_REQUEST");
    return id;
  }

  private static String choice(Map<String, Object> body, String key, Set<String> values) {
    String value = text(body, key, 20);
    if (!values.contains(value)) throw new ApiError(400, "INVALID_REQUEST");
    return value;
  }

  private static void checkFilter(String value, Set<String> values) {
    if (!value.isEmpty() && !values.contains(value)) throw new ApiError(400, "INVALID_REQUEST");
  }

  private static int integer(Map<String, Object> body, String key, int min, int max) {
    if (!(body.get(key) instanceof Integer value) || value < min || value > max)
      throw new ApiError(400, "INVALID_REQUEST");
    return value;
  }
}
