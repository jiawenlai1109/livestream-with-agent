package cn.livestream;

import cn.livestream.outbox.*;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Service
class CampaignService implements CampaignReservationGateway {
  final State s;
  final JdbcTemplate db;
  final TransactionTemplate tx;
  final OutboxWriter outbox;
  final ObjectMapper json = new ObjectMapper();
  Clock clock = Clock.systemUTC();

  CampaignService(State s, TransactionTemplate tx, OutboxWriter outbox) {
    this.s = s;
    this.db = s.db;
    this.tx = tx;
    this.outbox = outbox;
  }

  Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  static Timestamp ts(Instant t) {
    return Timestamp.from(t);
  }

  static Instant instant(Object t) {
    return ((Timestamp) t).toInstant();
  }

  void requireTx() {
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("reservation mutation requires an active transaction");
  }

  Map<String, Object> campaign(String id, boolean lock) {
    return db
        .queryForList("select * from campaigns where id=?" + (lock ? " for update" : ""), id)
        .stream()
        .findFirst()
        .orElseThrow(() -> new ApiError(404, "NOT_FOUND"));
  }

  String displayStatus(Map<String, Object> c, Instant now) {
    String state = (String) c.get("status");
    if (state.equals("DRAFT")) return state;
    if (!now.isBefore(instant(c.get("ends_at")))) return "ENDED";
    if (state.equals("PAUSED")) return state;
    return now.isBefore(instant(c.get("starts_at"))) ? "SCHEDULED" : "ACTIVE";
  }

  Map<String, Object> view(Map<String, Object> c, boolean ops) {
    var m = new LinkedHashMap<String, Object>();
    m.put("campaignId", c.get("id"));
    m.put("title", c.get("title"));
    m.put("entitlementName", c.get("entitlement_name"));
    m.put("amountFen", c.get("amount_fen"));
    m.put("currency", c.get("currency"));
    m.put("startsAt", instant(c.get("starts_at")).toString());
    m.put("endsAt", instant(c.get("ends_at")).toString());
    m.put("status", displayStatus(c, now()));
    if (ops) {
      m.put("totalStock", c.get("total_stock"));
      m.put("availableStock", c.get("available_stock"));
    }
    return m;
  }

  List<Map<String, Object>> list(boolean ops) {
    return db
        .queryForList(
            "select * from campaigns"
                + (ops ? "" : " where status<>'DRAFT'")
                + " order by starts_at,id")
        .stream()
        .map(c -> view(c, ops))
        .toList();
  }

  Map<String, Object> create(
      String title, String name, long amount, Instant starts, Instant ends, long stock) {
    String id = s.id();
    db.update(
        "insert into campaigns values (?,?,?,?,?,?,?,?,?,?)",
        id,
        title,
        name,
        amount,
        "CNY",
        ts(starts),
        ts(ends),
        "DRAFT",
        stock,
        stock);
    return view(campaign(id, false), true);
  }

  Map<String, Object> action(String id, String action) {
    return tx.execute(
        st -> {
          var c = campaign(id, true);
          String status = (String) c.get("status");
          String next =
              switch (action) {
                case "publish" ->
                    status.equals("DRAFT") && now().isBefore(instant(c.get("ends_at")))
                        ? "PUBLISHED"
                        : null;
                case "pause" ->
                    status.equals("PUBLISHED") && now().isBefore(instant(c.get("ends_at")))
                        ? "PAUSED"
                        : null;
                case "resume" ->
                    status.equals("PAUSED") && now().isBefore(instant(c.get("ends_at")))
                        ? "PUBLISHED"
                        : null;
                default -> null;
              };
          if (next == null) throw new ApiError(409, "STATE_CONFLICT");
          db.update("update campaigns set status=? where id=?", next, id);
          return view(campaign(id, false), true);
        });
  }

  Map<String, Object> attemptView(Map<String, Object> r) {
    var m = new LinkedHashMap<String, Object>();
    m.put("attemptId", r.get("attempt_id"));
    m.put("campaignId", r.get("campaign_id"));
    m.put("reservationId", r.get("id"));
    String status = "QUEUED";
    if (r.get("order_id") != null) status = "ORDER_CREATED";
    else if (r.get("state").equals("RELEASED") || !now().isBefore(instant(r.get("reserve_by"))))
      status = "EXPIRED";
    m.put("status", status);
    m.put("reserveBy", instant(r.get("reserve_by")).toString());
    m.put("orderId", r.get("order_id"));
    return m;
  }

  Map<String, Object> findAttempt(String user, String key) {
    return db
        .queryForList(
            "select * from campaign_reservations where user_id=? and attempt_key_hash=?",
            user,
            TradeService.keyHash(key))
        .stream()
        .findFirst()
        .orElse(null);
  }

  record Attempt(Map<String, Object> body, boolean created) {}

  private void requireActive(Map<String, Object> campaign, Instant at) {
    String state = displayStatus(campaign, at);
    if (state.equals("ACTIVE")) return;
    throw new ApiError(409, switch (state) {
      case "PAUSED" -> "CAMPAIGN_PAUSED";
      case "ENDED" -> "CAMPAIGN_ENDED";
      default -> "CAMPAIGN_NOT_OPEN";
    });
  }

  private Attempt readCurrentResult(String user, String campaign, String key) {
    var snapshot = db.queryForList("""
        select c.id requested_campaign,c.status,c.starts_at,c.ends_at,c.available_stock,
          prior_r.id,prior_r.campaign_id,prior_r.attempt_id,prior_r.state,prior_r.reserve_by,
          prior_r.order_id,slot_r.id qualification_id
        from accounts a
        left join campaigns c on c.id=?
        left join campaign_reservations prior_r on prior_r.user_id=a.id and prior_r.attempt_key_hash=?
        left join campaign_reservations slot_r on slot_r.campaign_id=c.id and slot_r.user_id=a.id
        where a.id=?
        """, campaign, TradeService.keyHash(key), user).stream().findFirst()
        .orElseThrow(() -> new ApiError(404, "NOT_FOUND"));
    if (snapshot.get("id") != null) {
      if (!campaign.equals(snapshot.get("campaign_id"))) throw new ApiError(409, "IDEMPOTENCY_CONFLICT");
      return new Attempt(attemptView(snapshot), false);
    }
    if (snapshot.get("requested_campaign") == null) throw new ApiError(404, "NOT_FOUND");
    requireActive(snapshot, now());
    if (snapshot.get("qualification_id") != null) throw new ApiError(409, "PURCHASE_LIMIT_REACHED");
    if (((Number) snapshot.get("available_stock")).longValue() <= 0) throw new ApiError(409, "SOLD_OUT");
    return null;
  }

  Attempt attempt(String user, String campaignId, String key) {
    var finished = readCurrentResult(user, campaignId, key);
    if (finished != null) return finished;
    return tx.execute(
        st -> {
          db.queryForObject("select id from accounts where id=? for update", String.class, user);
          var previous = findAttempt(user, key);
          if (previous != null) {
            if (!campaignId.equals(previous.get("campaign_id")))
              throw new ApiError(409, "IDEMPOTENCY_CONFLICT");
            return new Attempt(attemptView(previous), false);
          }
          var c = campaign(campaignId, true);
          Instant at = now();
          requireActive(c, at);
          if (!db.queryForList(
                  "select id from campaign_reservations where campaign_id=? and user_id=?",
                  campaignId,
                  user)
              .isEmpty()) throw new ApiError(409, "PURCHASE_LIMIT_REACHED");
          if (db.update(
                  "update campaigns set available_stock=available_stock-1 where id=? and"
                      + " available_stock>0",
                  campaignId)
              != 1) throw new ApiError(409, "SOLD_OUT");
          Instant ends = instant(c.get("ends_at")), reserveBy = at.plusSeconds(120);
          if (reserveBy.isAfter(ends)) reserveBy = ends;
          String id = s.id();
          db.update(
              "insert into campaign_reservations values (?,?,?,?,?,?,?,?,?)",
              id,
              campaignId,
              user,
              key,
              TradeService.keyHash(key),
              "RESERVED",
              null,
              ts(at),
              ts(reserveBy));
          var payload = new LinkedHashMap<String, Object>();
          payload.put("reservationId", id);
          payload.put("campaignId", campaignId);
          payload.put("userId", user);
          payload.put("amountFen", c.get("amount_fen"));
          payload.put("currency", c.get("currency"));
          payload.put("entitlementName", c.get("entitlement_name"));
          payload.put("reserveBy", reserveBy.toString());
          payload.put("endsAt", ends.toString());
          outbox.append(
              new OutboxEvent(
                  s.id(),
                  "seckill.reservation.created",
                  1,
                  id,
                  at,
                  json.writeValueAsString(payload)));
          return new Attempt(attemptView(findAttempt(user, key)), true);
        });
  }

  Map<String, Object> query(String user, String campaignId, String key) {
    var r = findAttempt(user, key);
    if (r == null || !campaignId.equals(r.get("campaign_id"))) throw new ApiError(404, "NOT_FOUND");
    return attemptView(r);
  }

  @Override
  public Reservation lock(String id) {
    requireTx();
    var rows = db.queryForList("select * from campaign_reservations where id=? for update", id);
    if (rows.isEmpty()) return null;
    var r = rows.getFirst();
    var c = campaign((String) r.get("campaign_id"), false);
    return new Reservation(
        (String) r.get("id"),
        (String) r.get("campaign_id"),
        (String) r.get("user_id"),
        ((Number) c.get("amount_fen")).longValue(),
        (String) c.get("currency"),
        (String) c.get("entitlement_name"),
        instant(r.get("reserve_by")),
        instant(c.get("ends_at")),
        (String) r.get("state"),
        (String) r.get("order_id"));
  }

  @Override
  public boolean markOrdered(String id, String orderId) {
    requireTx();
    return db.update(
            "update campaign_reservations set state='ORDERED',order_id=? where id=? and"
                + " state='RESERVED' and reserve_by>?",
            orderId,
            id,
            ts(now()))
        == 1;
  }

  @Override
  public boolean consume(String id) {
    requireTx();
    return db.update(
            "update campaign_reservations set state='CONSUMED' where id=? and state='ORDERED'", id)
        == 1;
  }

  @Override
  public boolean release(String id) {
    requireTx();
    var r = lock(id);
    if (r == null || !(r.state().equals("RESERVED") || r.state().equals("ORDERED"))) return false;
    if (db.update(
            "update campaign_reservations set state='RELEASED' where id=? and state=?",
            id,
            r.state())
        != 1) return false;
    db.update("update campaigns set available_stock=available_stock+1 where id=?", r.campaignId());
    return true;
  }

  @Scheduled(fixedDelayString = "${ls.campaign.expiry-delay-ms:5000}")
  void expireReservations() {
    var ids =
        db.queryForList(
            "select id from campaign_reservations where state='RESERVED' and reserve_by<=? order by"
                + " reserve_by limit 100",
            String.class,
            ts(now()));
    for (String id : ids)
      tx.executeWithoutResult(
          st -> {
            var r = lock(id);
            if (r != null && r.state().equals("RESERVED") && !now().isBefore(r.reserveBy()))
              release(id);
          });
  }
}

@RestController
@RequestMapping("/api/v1")
class CampaignApi {
  final CampaignService service;
  final State state;
  final CampaignRateLimiter rateLimiter;
  final CampaignPublicReader publicReader;
  final OperationsAudit audit;

  CampaignApi(
      CampaignService service,
      State state,
      CampaignRateLimiter rateLimiter,
      CampaignPublicReader publicReader,
      OperationsAudit audit) {
    this.service = service;
    this.state = state;
    this.rateLimiter = rateLimiter;
    this.publicReader = publicReader;
    this.audit = audit;
  }

  void operator(HttpServletRequest r) {
    state.operator(state.require(r));
  }

  void fields(Map<String, Object> b, String... keys) {
    if (b == null || !b.keySet().equals(Set.of(keys))) throw new ApiError(400, "INVALID_REQUEST");
  }

  String str(Map<String, Object> b, String key, int max) {
    if (!(b.get(key) instanceof String x) || x.isBlank() || x.length() > max)
      throw new ApiError(400, "INVALID_REQUEST");
    return x;
  }

  long positive(Map<String, Object> b, String key) {
    Object v = b.get(key);
    if (!(v instanceof Integer || v instanceof Long) || ((Number) v).longValue() <= 0)
      throw new ApiError(400, "INVALID_REQUEST");
    return ((Number) v).longValue();
  }

  String key(String key) {
    if (key == null || !key.matches("[A-Za-z0-9._:-]{1,100}"))
      throw new ApiError(400, "INVALID_REQUEST");
    return key;
  }

  void limit(String user) {
    rateLimiter.limit(user);
  }

  @GetMapping("/campaigns")
  Object list() {
    return publicReader.list();
  }

  @GetMapping("/ops/campaigns")
  Object ops(HttpServletRequest r) {
    operator(r);
    return Map.of("items", service.list(true));
  }

  @PostMapping("/ops/campaigns")
  ResponseEntity<?> create(@RequestBody Map<String, Object> b, HttpServletRequest r) {
    var actor = state.require(r);
    state.operator(actor);
    fields(b, "title", "entitlementName", "amountFen", "startsAt", "endsAt", "totalStock");
    String title = str(b, "title", 100), name = str(b, "entitlementName", 100);
    long amount = positive(b, "amountFen"), stock = positive(b, "totalStock");
    Instant starts = Instant.parse(str(b, "startsAt", 64)),
        ends = Instant.parse(str(b, "endsAt", 64));
    Instant minimum = Instant.parse("1970-01-01T00:00:01Z");
    Instant maximum = Instant.parse("2038-01-19T03:14:07Z");
    if (amount > 10_000_000
        || starts.isBefore(minimum)
        || ends.isAfter(maximum)
        || !ends.isAfter(starts)) throw new ApiError(400, "INVALID_REQUEST");
    return ResponseEntity.status(201).body(service.tx.execute(status -> {
      var created = service.create(title, name, amount, starts, ends, stock);
      audit.add(actor, "CAMPAIGN_CREATE", (String) created.get("campaignId"), "创建草稿", "DRAFT");
      return created;
    }));
  }

  @PostMapping("/ops/campaigns/{id}/{action}")
  Object action(
      @PathVariable String id,
      @PathVariable String action,
      @RequestBody Map<String, Object> b,
      HttpServletRequest r) {
    var actor = state.require(r);
    state.operator(actor);
    String reason = action;
    if (!b.isEmpty()) {
      fields(b, "reason");
      reason = str(b, "reason", 200).strip();
    }
    String auditReason = reason;
    var result = service.tx.execute(status -> {
      var changed = service.action(id, action);
      audit.add(actor, "CAMPAIGN_" + action.toUpperCase(java.util.Locale.ROOT), id,
          auditReason, (String) changed.get("status"));
      return changed;
    });
    publicReader.evict();
    return result;
  }

  @PostMapping("/campaigns/{id}/attempts")
  ResponseEntity<?> attempt(
      @PathVariable String id,
      @RequestHeader(value = "Idempotency-Key", required = false) String k,
      @RequestBody Map<String, Object> b,
      HttpServletRequest r) {
    String user = state.require(r).userId();
    fields(b);
    key(k);
    limit(user);
    var result = service.attempt(user, id, k);
    return ResponseEntity.status(result.created() ? 202 : 200).body(result.body());
  }

  @GetMapping("/campaigns/{id}/attempts/{attemptId}")
  Object query(@PathVariable String id, @PathVariable String attemptId, HttpServletRequest r) {
    return service.query(state.require(r).userId(), id, key(attemptId));
  }
}
