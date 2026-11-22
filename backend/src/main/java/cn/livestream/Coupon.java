package cn.livestream;

import jakarta.servlet.http.HttpServletRequest;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

@Service
class CouponService implements TradeCouponGateway {
  static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  final JdbcTemplate db;
  final TransactionTemplate tx;
  Clock clock = Clock.systemUTC();

  CouponService(JdbcTemplate db, TransactionTemplate tx) {
    this.db = db;
    this.tx = tx;
  }

  public Instant now() {
    return clock.instant();
  }

  LocalDate today() {
    return now().atZone(ZONE).toLocalDate();
  }

  Instant start(LocalDate d) {
    return d.atStartOfDay(ZONE).toInstant();
  }

  void welcome(String user) {
    requireTransaction();
    db.queryForObject("select id from accounts where id=? for update", String.class, user);
    // The account lock serializes repeated signals across instances.
    if (!db.queryForList("select user_id from welcome_coupon_grants where user_id=?", user)
        .isEmpty()) return;
    String id = UUID.randomUUID().toString();
    db.update("insert into welcome_coupon_grants values (?,?)", user, id);
    db.update(
        "insert into coupons values (?,?,?,?,?,?,?,?)",
        id,
        user,
        "WELCOME_20",
        "AVAILABLE",
        null,
        null,
        TradeService.ts(now()),
        null);
  }

  void ensureBatch(LocalDate date) {
    try {
      tx.executeWithoutResult(
          t -> {
            if (db.queryForList(
                    "select business_date from coupon_batches where business_date=?",
                    Date.valueOf(date))
                .isEmpty())
              db.update("insert into coupon_batches values (?,0)", Date.valueOf(date));
          });
    } catch (DuplicateKeyException ignored) {
      /* another instance created it */
    }
  }

  @Scheduled(cron = "0 0 0 * * *", zone = "Asia/Shanghai")
  void scheduledBatch() {
    ensureBatch(today());
  }

  Map<String, Object> daily(String user) {
    LocalDate date = today();
    ensureBatch(date);
    int claimed =
        db.queryForObject(
            "select claimed from coupon_batches where business_date=?",
            Integer.class,
            Date.valueOf(date));
    var rows =
        db.queryForList(
            "select id from coupons where user_id=? and coupon_type='DAILY_50' and business_date=?",
            user,
            Date.valueOf(date));
    var out = new LinkedHashMap<String, Object>();
    out.put("businessDate", date.toString());
    out.put("openAt", start(date).toString());
    out.put("expiresAt", start(date.plusDays(1)).toString());
    out.put("remaining", 100 - claimed);
    out.put("claimedCouponId", rows.isEmpty() ? null : rows.get(0).get("id"));
    return out;
  }

  record Claim(Map<String, Object> coupon, boolean created) {}

  Claim claim(String user) {
    LocalDate date = today();
    ensureBatch(date);
    return tx.execute(
        t -> {
          int count =
              db.queryForObject(
                  "select claimed from coupon_batches where business_date=? for update",
                  Integer.class,
                  Date.valueOf(date));
          var old =
              db.queryForList(
                  "select * from coupons where user_id=? and coupon_type='DAILY_50' and"
                      + " business_date=?",
                  user,
                  Date.valueOf(date));
          // Crossing midnight while waiting for the batch lock must not return yesterday's coupon.
          if (!today().equals(date)) throw new ApiError(409, "COUPON_EXPIRED");
          if (!old.isEmpty()) return new Claim(view(old.get(0)), false);
          if (count >= 100) throw new ApiError(409, "COUPON_SOLD_OUT");
          String id = UUID.randomUUID().toString();
          db.update(
              "insert into coupons values (?,?,?,?,?,?,?,?)",
              id,
              user,
              "DAILY_50",
              "AVAILABLE",
              Date.valueOf(date),
              null,
              TradeService.ts(now()),
              TradeService.ts(start(date.plusDays(1))));
          db.update(
              "update coupon_batches set claimed=claimed+1 where business_date=?",
              Date.valueOf(date));
          return new Claim(
              view(db.queryForList("select * from coupons where id=?", id).get(0)), true);
        });
  }

  Map<String, Object> view(Map<String, Object> r) {
    var m = new LinkedHashMap<String, Object>();
    m.put("couponId", r.get("id"));
    m.put("type", r.get("coupon_type"));
    Timestamp exp = (Timestamp) r.get("expires_at");
    String status = (String) r.get("status");
    if (!status.equals("REDEEMED") && exp != null && !now().isBefore(exp.toInstant()))
      status = "EXPIRED";
    m.put("status", status);
    m.put("createdAt", TradeService.time(r.get("created_at")));
    m.put("expiresAt", exp == null ? null : exp.toInstant().toString());
    return m;
  }

  List<Map<String, Object>> list(String user) {
    return db
        .queryForList(
            "select * from coupons where user_id=? order by created_at desc,id desc", user)
        .stream()
        .map(this::view)
        .toList();
  }

  Map<String, Object> lockedCoupon(String user, String id) {
    var rows =
        db.queryForList("select * from coupons where id=? and user_id=? for update", id, user);
    if (rows.isEmpty()) throw new ApiError(409, "COUPON_UNAVAILABLE");
    return rows.get(0);
  }

  Quote calculate(Map<String, Object> c, long original) {
    Timestamp expires = (Timestamp) c.get("expires_at");
    if (expires != null && !now().isBefore(expires.toInstant()))
      throw new ApiError(409, "COUPON_EXPIRED");
    if (!"AVAILABLE".equals(c.get("status"))) throw new ApiError(409, "COUPON_UNAVAILABLE");
    long discount =
        "DAILY_50".equals(c.get("coupon_type")) ? Math.min(original / 2, 5000) : original / 5;
    return new Quote(
        discount, original - discount, original / 10, expires == null ? null : expires.toInstant());
  }

  public Quote quote(String user, String id, long original) {
    var rows = db.queryForList("select * from coupons where id=? and user_id=?", id, user);
    if (rows.isEmpty()) throw new ApiError(409, "COUPON_UNAVAILABLE");
    return calculate(rows.get(0), original);
  }

  void requireTransaction() {
    if (!org.springframework.transaction.support.TransactionSynchronizationManager
        .isActualTransactionActive())
      throw new IllegalStateException("coupon mutation requires an active transaction");
  }

  public Quote reserve(String user, String id, long original, String order) {
    requireTransaction();
    var q = calculate(lockedCoupon(user, id), original);
    db.update("update coupons set status='RESERVED',reserved_order_id=? where id=?", order, id);
    return q;
  }

  public void redeem(String user, String id, String order, Instant decidedAt) {
    requireTransaction();
    var c = lockedCoupon(user, id);
    if (!"RESERVED".equals(c.get("status")) || !order.equals(c.get("reserved_order_id")))
      throw new ApiError(409, "COUPON_UNAVAILABLE");
    Timestamp expires = (Timestamp) c.get("expires_at");
    if (expires != null && !decidedAt.isBefore(expires.toInstant()))
      throw new ApiError(409, "COUPON_EXPIRED");
    db.update("update coupons set status='REDEEMED' where id=?", id);
  }

  public void release(String user, String id, String order) {
    requireTransaction();
    var c = lockedCoupon(user, id);
    if ("RESERVED".equals(c.get("status")) && order.equals(c.get("reserved_order_id")))
      db.update(
          "update coupons set status=?,reserved_order_id=null where id=?",
          c.get("expires_at") != null
                  && !now().isBefore(((Timestamp) c.get("expires_at")).toInstant())
              ? "EXPIRED"
              : "AVAILABLE",
          id);
  }
}

@RestController
@RequestMapping("/api/v1")
class CouponApi {
  final CouponService coupons;
  final State state;
  final TradeService trade;

  CouponApi(CouponService coupons, State state, TradeService trade) {
    this.coupons = coupons;
    this.state = state;
    this.trade = trade;
  }

  @GetMapping("/coupons/daily")
  Object daily(HttpServletRequest q) {
    return coupons.daily(state.require(q).userId());
  }

  @PostMapping("/coupons/daily/claim")
  ResponseEntity<?> claim(HttpServletRequest q) {
    var c = coupons.claim(state.require(q).userId());
    return ResponseEntity.status(c.created() ? 201 : 200).body(c.coupon());
  }

  @GetMapping("/coupons")
  Object list(HttpServletRequest q) {
    String user = state.require(q).userId();
    trade.closeExpired(user);
    return Map.of("items", coupons.list(user));
  }
}
