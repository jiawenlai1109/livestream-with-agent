package cn.livestream;

import cn.livestream.outbox.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Service
class TradeService {
  final State s;
  final JdbcTemplate db;
  final TransactionTemplate tx;
  final OutboxWriter outbox;
  final TradeCouponGateway coupons;
  final ObjectMapper json = new ObjectMapper();
  final String sharedLock;

  TradeService(State s, TransactionTemplate tx, OutboxWriter outbox, TradeCouponGateway coupons) {
    this.s = s;
    this.db = s.db;
    this.tx = tx;
    this.outbox = outbox;
    this.coupons = coupons;
    this.sharedLock = Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)
        connection -> connection.getMetaData().getDatabaseProductName().contains("MySQL")))
        ? " for share" : " for update";
  }

  static String keyHash(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static Timestamp ts(Instant x) {
    return Timestamp.from(x);
  }

  static String time(Object o) {
    return ((Timestamp) o).toInstant().toString();
  }

  void lock(String user) {
    db.queryForObject("select id from accounts where id=? for update", String.class, user);
  }

  long wallet(String user) {
    var rows = db.queryForList("select balance_coins from wallets where user_id=?", user);
    return rows.isEmpty() ? 0 : ((Number) rows.get(0).get("balance_coins")).longValue();
  }

  long change(String user, long delta, String type, String business, Instant now) {
    var locked =
        db.queryForList("select balance_coins from wallets where user_id=? for update", user);
    long before = locked.isEmpty() ? 0 : ((Number) locked.get(0).get("balance_coins")).longValue();
    long after = Math.addExact(before, delta);
    if (after < 0) throw new ApiError(409, "INSUFFICIENT_BALANCE");
    if (db.update("update wallets set balance_coins=? where user_id=?", after, user) == 0)
      db.update("insert into wallets values (?,?)", user, after);
    db.update(
        "insert into wallet_ledger values (?,?,?,?,?,?,?)",
        s.id(),
        user,
        type,
        business,
        delta,
        after,
        ts(now));
    return after;
  }

  String write(Object o) {
    return json.writeValueAsString(o);
  }

  void event(String type, String id, Instant at, Map<String, Object> payload) {
    outbox.append(new OutboxEvent(s.id(), type, 1, id, at, write(payload)));
  }

  Map<String, Object> gift(Map<String, Object> r) {
    return Map.of(
        "orderId",
        r.get("id"),
        "roomId",
        r.get("room_id"),
        "sessionId",
        r.get("session_id"),
        "giftId",
        r.get("gift_id"),
        "quantity",
        r.get("quantity"),
        "priceVersion",
        r.get("price_version"),
        "totalCoins",
        r.get("total_coins"),
        "balanceCoins",
        r.get("balance_coins"),
        "status",
        "REFUNDED".equals(r.get("refund_status")) ? "REFUNDED" : "COMPLETED",
        "createdAt",
        time(r.get("created_at")));
  }

  Map<String, Object> recharge(Map<String, Object> r) {
    var m = new LinkedHashMap<String, Object>();
    m.put("orderId", r.get("id"));
    m.put("originalAmountFen", r.get("original_fen"));
    m.put("discountFen", r.get("discount_fen"));
    m.put("payableAmountFen", r.get("payable_fen"));
    m.put("creditedCoins", r.get("credited_coins"));
    m.put("currency", "CNY");
    m.put("couponId", r.get("coupon_id"));
    m.put("status", r.get("status"));
    m.put("createdAt", time(r.get("created_at")));
    m.put("payBy", time(r.get("pay_by")));
    return m;
  }

  Map<String, Object> one(String sql, Object... args) {
    var rows = db.queryForList(sql, args);
    if (rows.isEmpty()) throw new ApiError(404, "NOT_FOUND");
    return rows.get(0);
  }

  Map<String, Object> createGift(
      String user, String key, String room, String sid, String gift, int qty, String version) {
    return tx.execute(
        t -> {
          lock(user);
          String storedKey = keyHash(key);
          var old =
              db.queryForList(
                  "select g.*,f.status refund_status from gift_orders g left join gift_refunds f"
                      + " on f.order_id=g.id where g.user_id=? and g.idem_key=?", user, storedKey);
          if (!old.isEmpty()) {
            var r = old.get(0);
            if (!room.equals(r.get("room_id"))
                || !sid.equals(r.get("session_id"))
                || !gift.equals(r.get("gift_id"))
                || qty != ((Number) r.get("quantity")).intValue()
                || !version.equals(r.get("price_version")))
              throw new ApiError(409, "IDEMPOTENCY_CONFLICT");
            return gift(r);
          }
          var rooms =
              db.queryForList(
                  "select host_id,status,session_id from rooms where id=?" + sharedLock, room);
          if (rooms.isEmpty()
              || !"LIVE".equals(rooms.get(0).get("status"))
              || !sid.equals(rooms.get(0).get("session_id")))
            throw new ApiError(409, "STALE_SESSION");
          var gifts =
              db.queryForList(
                  "select * from gift_catalog where id=? and available=true" + sharedLock, gift);
          if (gifts.isEmpty()) throw new ApiError(409, "GIFT_UNAVAILABLE");
          var g = gifts.get(0);
          if (!version.equals(g.get("price_version"))) throw new ApiError(409, "PRICE_CHANGED");
          long total = Math.multiplyExact(((Number) g.get("unit_coins")).longValue(), qty);
          String id = s.id();
          Instant now = Instant.now();
          long balance = change(user, -total, "GIFT", id, now);
          db.update(
              "insert into gift_orders values (?,?,?,?,?,?,?,?,?,?,?)",
              id,
              user,
              storedKey,
              room,
              sid,
              gift,
              qty,
              version,
              total,
              balance,
              ts(now));
          event(
              "gift.sent",
              id,
              now,
              Map.of(
                  "orderId",
                  id,
                  "senderId",
                  user,
                  "hostId",
                  rooms.get(0).get("host_id"),
                  "roomId",
                  room,
                  "sessionId",
                  sid,
                  "giftId",
                  gift,
                  "quantity",
                  qty,
                  "totalCoins",
                  total));
          return gift(one("select * from gift_orders where id=?", id));
        });
  }

  Map<String, Object> createRecharge(String user, String key, long original, String coupon) {
    return tx.execute(
        t -> {
          lock(user);
          closeExpiredLocked(user);
          String storedKey = keyHash(key);
          var old =
              db.queryForList(
                  "select * from recharge_orders where user_id=? and idem_key=?", user, storedKey);
          if (!old.isEmpty()) {
            var r = old.get(0);
            if (original != ((Number) r.get("original_fen")).longValue()
                || !Objects.equals(coupon, r.get("coupon_id")))
              throw new ApiError(409, "IDEMPOTENCY_CONFLICT");
            return recharge(r);
          }
          String id = s.id();
          Instant now = coupons.now();
          var q =
              coupon == null
                  ? new TradeCouponGateway.Quote(0, original, original / 10, null)
                  : coupons.reserve(user, coupon, original, id);
          db.update(
              "insert into recharge_orders values (?,?,?,?,?,?,?,?,?,?,?)",
              id,
              user,
              storedKey,
              original,
              q.discountFen(),
              q.payableFen(),
              q.creditedCoins(),
              coupon,
              "PENDING_PAYMENT",
              ts(now),
              ts(
                  q.expiresAt() != null && q.expiresAt().isBefore(now.plusSeconds(900))
                      ? q.expiresAt()
                      : now.plusSeconds(900)));
          return recharge(one("select * from recharge_orders where id=?", id));
        });
  }

  void closeExpired(String user) {
    tx.executeWithoutResult(
        t -> {
          lock(user);
          closeExpiredLocked(user);
        });
  }

  void closeExpiredLocked(String user) {
    var orders =
        db.queryForList(
            "select * from recharge_orders where user_id=? and status='PENDING_PAYMENT' and"
                + " pay_by<=? order by id for update",
            user,
            ts(coupons.now()));
    for (var r : orders) {
      db.update("update recharge_orders set status='CLOSED' where id=?", r.get("id"));
      if (r.get("coupon_id") != null)
        coupons.release(user, (String) r.get("coupon_id"), (String) r.get("id"));
    }
  }

  @org.springframework.scheduling.annotation.Scheduled(
      fixedDelayString = "${ls.recharge.expiry-scan-ms:60000}")
  void closeExpiredOrders() {
    var users =
        db.queryForList(
            "select distinct user_id from recharge_orders where status='PENDING_PAYMENT' and"
                + " pay_by<=?",
            ts(coupons.now()));
    for (var r : users) closeExpired((String) r.get("user_id"));
  }

  record Payment(
      String notificationId,
      String providerPaymentId,
      String orderId,
      long amountFen,
      String currency,
      String result) {}

  record Outcome(int status, String code, String orderId, String orderStatus) {}

  Outcome payment(Payment p) {
    for (int attempt = 0; ; attempt++) {
      try {
        return paymentAttempt(p);
      } catch (org.springframework.dao.DuplicateKeyException
          | org.springframework.dao.ConcurrencyFailureException e) {
        if (attempt >= 4) throw e;
      }
    }
  }

  Outcome paymentAttempt(Payment p) {
    return tx.execute(
        t -> {
          String notificationKey = keyHash(p.notificationId());
          String providerKey = keyHash(p.providerPaymentId());
          var prior =
              db.queryForList(
                  "select * from payment_notifications where notification_id=?", notificationKey);
          if (!prior.isEmpty()) {
            var n = prior.get(0);
            if (!providerKey.equals(n.get("provider_payment_id"))
                || !p.orderId().equals(n.get("order_id"))
                || p.amountFen() != ((Number) n.get("amount_fen")).longValue()
                || !p.currency().equals(n.get("currency"))
                || !p.result().equals(n.get("result")))
              return new Outcome(409, "PAYMENT_CONFLICT", null, null);
            String outcome = (String) n.get("outcome");
            if (!outcome.equals("OK")) return failedPayment(outcome);
            var r = one("select * from recharge_orders where id=?", p.orderId());
            return new Outcome(200, null, p.orderId(), (String) r.get("status"));
          }
          var owners =
              db.queryForList("select user_id from recharge_orders where id=?", p.orderId());
          if (!owners.isEmpty()) lock((String) owners.get(0).get("user_id"));
          var rows =
              db.queryForList("select * from recharge_orders where id=? for update", p.orderId());
          if (rows.isEmpty()) {
            recordPayment(p, notificationKey, providerKey, "NOT_FOUND");
            return failedPayment("NOT_FOUND");
          }
          var r = rows.get(0);
          String outcome = "OK";
          var provider =
              db.queryForList(
                  "select order_id from payment_provider_ids where provider_payment_id=?",
                  providerKey);
          if (!provider.isEmpty() && !p.orderId().equals(provider.get(0).get("order_id")))
            outcome = "PAYMENT_CONFLICT";
          else if (p.amountFen() != ((Number) r.get("payable_fen")).longValue()
              || !p.currency().equals("CNY")) outcome = "PAYMENT_MISMATCH";
          if (outcome.equals("OK")) {
            if (provider.isEmpty())
              db.update("insert into payment_provider_ids values (?,?)", providerKey, p.orderId());
            String status = (String) r.get("status");
            Instant now = coupons.now();
            if (status.equals("PENDING_PAYMENT")
                && !now.isBefore(((Timestamp) r.get("pay_by")).toInstant())) {
              db.update("update recharge_orders set status='CLOSED' where id=?", p.orderId());
              if (r.get("coupon_id") != null)
                coupons.release(
                    (String) r.get("user_id"), (String) r.get("coupon_id"), p.orderId());
              status = "CLOSED";
            }
            if (status.equals("PENDING_PAYMENT") && p.result().equals("SUCCEEDED")) {
              String user = (String) r.get("user_id");
              if (r.get("coupon_id") != null)
                coupons.redeem(user, (String) r.get("coupon_id"), p.orderId(), now);
              change(
                  user,
                  ((Number) r.get("credited_coins")).longValue(),
                  "RECHARGE",
                  p.orderId(),
                  now);
              db.update("update recharge_orders set status='PAID' where id=?", p.orderId());
              event(
                  "payment.recharge.succeeded",
                  p.orderId(),
                  now,
                  Map.of(
                      "orderId",
                      p.orderId(),
                      "userId",
                      user,
                      "providerPaymentId",
                      p.providerPaymentId(),
                      "originalAmountFen",
                      r.get("original_fen"),
                      "discountFen",
                      r.get("discount_fen"),
                      "payableAmountFen",
                      r.get("payable_fen"),
                      "creditedCoins",
                      r.get("credited_coins"),
                      "currency",
                      "CNY"));
            }
          }
          recordPayment(p, notificationKey, providerKey, outcome);
          if (!outcome.equals("OK")) return failedPayment(outcome);
          return new Outcome(
              200,
              null,
              p.orderId(),
              (String) one("select * from recharge_orders where id=?", p.orderId()).get("status"));
        });
  }

  private void recordPayment(
      Payment payment, String notificationKey, String providerKey, String outcome) {
    db.update(
        "insert into payment_notifications values (?,?,?,?,?,?,?,?)",
        notificationKey,
        providerKey,
        payment.orderId(),
        payment.amountFen(),
        payment.currency(),
        payment.result(),
        outcome,
        ts(Instant.now()));
  }

  private Outcome failedPayment(String outcome) {
    return new Outcome(outcome.equals("NOT_FOUND") ? 404 : 409, outcome, null, null);
  }
}

@RestController
@RequestMapping("/api/v1")
class TradeApi {
  private static final int MAX_PAYMENT_BODY_BYTES = 8192;
  final TradeService t;
  final State s;
  final SeckillService seckill;
  final ObjectMapper json = new ObjectMapper();

  @Value("${ls.payment-secret:}")
  String secret;

  @Value("${LS_SIM_PAYMENT_ENABLED:false}")
  boolean simulateEnabled;

  TradeApi(TradeService t, State s, SeckillService seckill) {
    this.t = t;
    this.s = s;
    this.seckill = seckill;
  }

  String key(String k) {
    if (k == null || !k.matches("[A-Za-z0-9._:-]{1,100}"))
      throw new ApiError(400, "INVALID_REQUEST");
    return k;
  }

  String str(Map<String, Object> m, String k, int max) {
    Object v = m.get(k);
    if (!(v instanceof String x) || x.isBlank() || x.length() > max)
      throw new ApiError(400, "INVALID_REQUEST");
    return x;
  }

  long num(Map<String, Object> m, String k, long min, long max) {
    Object v = m.get(k);
    if (!(v instanceof Integer || v instanceof Long)) throw new ApiError(400, "INVALID_REQUEST");
    long n = ((Number) v).longValue();
    if (n < min || n > max) throw new ApiError(400, "INVALID_REQUEST");
    return n;
  }

  void fields(Map<String, Object> b, Set<String> required, Set<String> allowed) {
    if (b == null || !b.keySet().containsAll(required) || !allowed.containsAll(b.keySet()))
      throw new ApiError(400, "INVALID_REQUEST");
  }

  int[] page(String limit, String offset) {
    try {
      int l = limit == null ? 20 : Integer.parseInt(limit),
          o = offset == null ? 0 : Integer.parseInt(offset);
      if (l < 1 || l > 100 || o < 0) throw new IllegalArgumentException();
      return new int[] {l, o};
    } catch (NumberFormatException e) {
      throw new ApiError(400, "INVALID_REQUEST");
    }
  }

  Map<String, Object> list(List<?> items, int[] p) {
    return Map.of("items", items, "limit", p[0], "offset", p[1]);
  }

  @GetMapping("/wallet")
  Object wallet(HttpServletRequest q) {
    return Map.of("balanceCoins", t.wallet(s.require(q).userId()));
  }

  @GetMapping("/wallet/ledger")
  Object ledger(
      HttpServletRequest q,
      @RequestParam(required = false) String limit,
      @RequestParam(required = false) String offset) {
    String u = s.require(q).userId();
    int[] p = page(limit, offset);
    var rows =
        t.db.queryForList(
            "select * from wallet_ledger where user_id=? order by created_at desc,id desc limit ?"
                + " offset ?",
            u,
            p[0],
            p[1]);
    return list(
        rows.stream()
            .map(
                r ->
                    Map.of(
                        "entryId",
                        r.get("id"),
                        "type",
                        r.get("entry_type"),
                        "businessId",
                        r.get("business_id"),
                        "deltaCoins",
                        r.get("delta_coins"),
                        "balanceCoins",
                        r.get("balance_coins"),
                        "createdAt",
                        TradeService.time(r.get("created_at"))))
            .toList(),
        p);
  }

  @GetMapping("/gift-catalog")
  Object catalog(HttpServletRequest q) {
    s.require(q);
    var rows = t.db.queryForList("select * from gift_catalog where available=true order by id");
    return Map.of(
        "items",
        rows.stream()
            .map(
                r -> {
                  var m = new LinkedHashMap<String, Object>();
                  m.put("giftId", r.get("id"));
                  m.put("name", r.get("name"));
                  m.put("iconUrl", r.get("icon_url"));
                  m.put("unitCoins", r.get("unit_coins"));
                  m.put("priceVersion", r.get("price_version"));
                  return m;
                })
            .toList());
  }

  @PostMapping("/gifts")
  ResponseEntity<?> gift(
      HttpServletRequest q,
      @RequestHeader(value = "Idempotency-Key", required = false) String k,
      @RequestBody Map<String, Object> b) {
    String u = s.require(q).userId();
    fields(
        b,
        Set.of("roomId", "sessionId", "giftId", "quantity", "priceVersion"),
        Set.of("roomId", "sessionId", "giftId", "quantity", "priceVersion"));
    return ResponseEntity.status(201)
        .body(
            t.createGift(
                u,
                key(k),
                str(b, "roomId", 36),
                str(b, "sessionId", 36),
                str(b, "giftId", 36),
                (int) num(b, "quantity", 1, 100),
                str(b, "priceVersion", 36)));
  }

  @GetMapping("/gifts/{id}")
  Object giftById(HttpServletRequest q, @PathVariable String id) {
    return t.gift(
        t.one("select g.*,f.status refund_status from gift_orders g left join gift_refunds f"
            + " on f.order_id=g.id where g.id=? and g.user_id=?", id, s.require(q).userId()));
  }

  @GetMapping("/gifts")
  Object gifts(
      HttpServletRequest q,
      @RequestParam(required = false) String limit,
      @RequestParam(required = false) String offset) {
    String u = s.require(q).userId();
    int[] p = page(limit, offset);
    return list(
        t
            .db
            .queryForList(
                "select g.*,f.status refund_status from gift_orders g left join gift_refunds f"
                    + " on f.order_id=g.id where g.user_id=? order by g.created_at desc,g.id desc limit ? offset ?",
                u,
                p[0],
                p[1])
            .stream()
            .map(t::gift)
            .toList(),
        p);
  }

  @GetMapping("/anchor/income")
  Object income(
      HttpServletRequest q,
      @RequestParam(required = false) String limit,
      @RequestParam(required = false) String offset) {
    var u = s.require(q);
    if (!u.role().equals("HOST") && !u.role().equals("ADMIN")) throw new ApiError(403, "FORBIDDEN");
    int[] p = page(limit, offset);
    return list(
        t
            .db
            .queryForList(
                "select a.*,coalesce(r.amount_coins,0) reversal_coins from anchor_income a"
                    + " left join anchor_income_reversals r on r.order_id=a.order_id"
                    + " where a.host_id=? order by a.created_at desc,a.order_id desc"
                    + " limit ? offset ?",
                u.userId(),
                p[0],
                p[1])
            .stream()
            .map(
                r ->
                    Map.of(
                        "orderId",
                        r.get("order_id"),
                        "roomId",
                        r.get("room_id"),
                        "sessionId",
                        r.get("session_id"),
                        "amountCoins",
                        r.get("amount_coins"),
                        "netCoins",
                        ((Number) r.get("amount_coins")).longValue() + ((Number) r.get("reversal_coins")).longValue(),
                        "reversalCoins",
                        r.get("reversal_coins"),
                        "createdAt",
                        TradeService.time(r.get("created_at"))))
            .toList(),
        p);
  }

  record RechargeInput(long amount, String couponId) {}

  RechargeInput rechargeInput(Map<String, Object> b) {
    fields(b, Set.of("originalAmountFen"), Set.of("originalAmountFen", "couponId"));
    long amount = num(b, "originalAmountFen", 10, 10000000);
    if (amount % 10 != 0) throw new ApiError(400, "INVALID_REQUEST");
    return new RechargeInput(amount, b.containsKey("couponId") ? str(b, "couponId", 36) : null);
  }

  @PostMapping("/recharges/quote")
  Object quote(HttpServletRequest request, @RequestBody Map<String, Object> body) {
    String user = s.require(request).userId();
    var input = rechargeInput(body);
    var q =
        input.couponId() == null
            ? new TradeCouponGateway.Quote(0, input.amount(), input.amount() / 10, null)
            : t.coupons.quote(user, input.couponId(), input.amount());
    var out = new LinkedHashMap<String, Object>();
    out.put("originalAmountFen", input.amount());
    out.put("discountFen", q.discountFen());
    out.put("payableAmountFen", q.payableFen());
    out.put("creditedCoins", q.creditedCoins());
    out.put("currency", "CNY");
    out.put("couponId", input.couponId());
    return out;
  }

  @PostMapping("/recharges")
  ResponseEntity<?> recharge(
      HttpServletRequest q,
      @RequestHeader(value = "Idempotency-Key", required = false) String k,
      @RequestBody Map<String, Object> b) {
    String u = s.require(q).userId();
    var input = rechargeInput(b);
    return ResponseEntity.status(201)
        .body(t.createRecharge(u, key(k), input.amount(), input.couponId()));
  }

  @GetMapping("/recharges/{id}")
  Object rechargeById(HttpServletRequest q, @PathVariable String id) {
    String user = s.require(q).userId();
    t.closeExpired(user);
    return t.recharge(t.one("select * from recharge_orders where id=? and user_id=?", id, user));
  }

  @PostMapping("/recharges/{id}/simulate-payment")
  Object simulatePayment(
      HttpServletRequest q,
      @PathVariable String id,
      @RequestBody(required = false) Map<String, Object> body) {
    if (!simulateEnabled) throw new ApiError(404, "NOT_FOUND");
    String user = s.require(q).userId();
    if (body != null && !body.isEmpty()) throw new ApiError(400, "INVALID_REQUEST");
    var order = t.one("select * from recharge_orders where id=? and user_id=?", id, user);
    id = (String) order.get("id");
    var result =
        t.payment(
            new TradeService.Payment(
                "demo-notification-" + id,
                "demo-payment-" + id,
                id,
                ((Number) order.get("payable_fen")).longValue(),
                "CNY",
                "SUCCEEDED"));
    if (result.status() != 200) throw new ApiError(result.status(), result.code());
    return Map.of("orderId", id, "status", result.orderStatus());
  }

  @PostMapping(value = "/payments/simulated/notifications", consumes = "application/json")
  Object payment(
      @RequestHeader(value = "X-LS-Payment-Signature", required = false) String sig,
      HttpServletRequest request)
      throws IOException {
    byte[] bytes = request.getInputStream().readNBytes(MAX_PAYMENT_BODY_BYTES + 1);
    if (bytes.length > MAX_PAYMENT_BODY_BYTES) throw new ApiError(413, "PAYMENT_BODY_TOO_LARGE");
    return signedPayment(sig, bytes);
  }

  Object signedPayment(String sig, byte[] bytes) {
    try {
      if (secret.isEmpty() || sig == null || !sig.matches("[0-9a-fA-F]{64}"))
        throw new ApiError(401, "UNAUTHENTICATED");
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      if (!MessageDigest.isEqual(mac.doFinal(bytes), HexFormat.of().parseHex(sig)))
        throw new ApiError(401, "UNAUTHENTICATED");
    } catch (ApiError e) {
      t.db.update(
          "insert into payment_rejections values (?,?,?)",
          s.id(),
          "INVALID_SIGNATURE",
          TradeService.ts(Instant.now()));
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    Map<String, Object> b;
    try {
      b = json.readValue(bytes, Map.class);
    } catch (Exception e) {
      throw new ApiError(400, "INVALID_REQUEST");
    }
    fields(
        b,
        Set.of("notificationId", "providerPaymentId", "orderId", "amountFen", "currency", "result"),
        Set.of(
            "notificationId", "providerPaymentId", "orderId", "amountFen", "currency", "result"));
    String result = str(b, "result", 20);
    if (!List.of("SUCCEEDED", "FAILED").contains(result))
      throw new ApiError(400, "INVALID_REQUEST");
    String orderId = str(b, "orderId", 36);
    boolean isSeckill = seckill.ownsOrder(orderId);
    var payment = new TradeService.Payment(
        str(b, "notificationId", 100), str(b, "providerPaymentId", 100),
        orderId, num(b, "amountFen", 0, isSeckill ? Long.MAX_VALUE : 10000000),
        str(b, "currency", 3), result);
    var out = isSeckill ? seckill.payment(payment) : t.payment(payment);
    if (out.status() != 200) throw new ApiError(out.status(), out.code());
    return Map.of("orderId", out.orderId(), "status", out.orderStatus());
  }
}

@Component
class GiftSentHandler implements OutboxHandler {
  final JdbcTemplate db;
  final SocketHub hub;
  final ObjectMapper json = new ObjectMapper();

  GiftSentHandler(JdbcTemplate db, SocketHub hub) {
    this.db = db;
    this.hub = hub;
  }

  public String eventType() {
    return "gift.sent";
  }

  Map<String, Object> payload(OutboxEvent e) {
    return json.readValue(e.payloadJson(), Map.class);
  }

  public void handle(OutboxEvent e) {
    var p = payload(e);
    db.queryForObject(
        "select id from gift_orders where id=? for update", String.class, p.get("orderId"));
    if (refunded(p.get("orderId"))) return;
    if (db.queryForList("select order_id from anchor_income where order_id=?", p.get("orderId"))
        .isEmpty())
      db.update(
          "insert into anchor_income values (?,?,?,?,?,?)",
          p.get("orderId"),
          p.get("hostId"),
          p.get("roomId"),
          p.get("sessionId"),
          p.get("totalCoins"),
          Timestamp.from(e.occurredAt()));
  }

  public void afterCommit(OutboxEvent e) {
    var p = payload(e);
    if (e.occurredAt().plusSeconds(30).isBefore(Instant.now()) || refunded(p.get("orderId"))) return;
    var frame = new LinkedHashMap<String, Object>();
    frame.put("type", "gift.display");
    frame.put("eventId", e.eventId());
    for (String k :
        List.of("roomId", "sessionId", "orderId", "senderId", "giftId", "quantity", "totalCoins"))
      frame.put(k, p.get(k));
    frame.put("occurredAt", e.occurredAt().toString());
    hub.giftDisplay((String) p.get("roomId"), (String) p.get("sessionId"), frame);
  }

  private boolean refunded(Object id) {
    return !db.queryForList("select order_id from gift_refunds where order_id=? and status='REFUNDED'", id).isEmpty();
  }
}

@Component
class GiftRefundedHandler implements OutboxHandler {
  private final JdbcTemplate db;

  GiftRefundedHandler(JdbcTemplate db) { this.db = db; }

  public String eventType() { return "gift.refunded"; }

  public void handle(OutboxEvent event) {
    String id = event.aggregateId();
    db.queryForObject("select id from gift_orders where id=? for update", String.class, id);
    if (db.queryForList("select 1 from anchor_income_reversals where order_id=?", id).isEmpty())
      db.update("insert into anchor_income_reversals(order_id,amount_coins,created_at)"
          + " select a.order_id,-a.amount_coins,? from anchor_income a join gift_refunds f"
          + " on f.order_id=a.order_id where a.order_id=? and f.status='REFUNDED'", TradeService.ts(event.occurredAt()), id);
  }
}

@Component
class RechargeSucceededHandler implements OutboxHandler {
  public String eventType() {
    return "payment.recharge.succeeded";
  }

  public void handle(OutboxEvent e) {}
}
