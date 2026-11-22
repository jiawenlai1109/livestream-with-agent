package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.*;

@SpringBootTest(properties = {"ls.outbox.relay.enabled=false", "LS_SIM_PAYMENT_ENABLED=true"})
class CouponTest {
  @Autowired CouponService coupons;
  @Autowired TradeService trade;
  @Autowired TradeApi api;
  @Autowired State state;
  @Autowired Api auth;

  @AfterEach
  void reset() {
    coupons.clock = Clock.systemUTC();
  }

  String user() {
    String id = UUID.randomUUID().toString();
    state.db.update(
        "insert into accounts values (?,?,?,?)", id, id.substring(0, 32), "x", "VIEWER");
    return id;
  }

  @Test
  void welcomeRegistrationAndPricing() {
    var response =
        auth.register(
            Map.of(
                "username",
                "a" + UUID.randomUUID().toString().substring(0, 20),
                "password",
                "password123"),
            new MockHttpServletResponse());
    var body = (Map<?, ?>) response.getBody();
    String user = (String) body.get("userId");
    trade.tx.executeWithoutResult(t -> coupons.welcome(user));
    assertEquals(1, coupons.list(user).size());
    String coupon = (String) coupons.list(user).get(0).get("couponId");
    assertEquals(2000, coupons.quote(user, coupon, 10000).discountFen());
    var order = trade.createRecharge(user, "welcome", 10000, coupon);
    assertEquals(8000, ((Number) order.get("payableAmountFen")).longValue());
    var payment =
        trade.payment(
            new TradeService.Payment(
                "welcome-n-" + user,
                "welcome-p-" + user,
                (String) order.get("orderId"),
                8000,
                "CNY",
                "SUCCEEDED"));
    assertEquals("PAID", payment.orderStatus());
    assertEquals(1000, trade.wallet(user));
    assertEquals("REDEEMED", coupons.list(user).get(0).get("status"));
  }

  @Test
  void midnightAndExpiryRelease() {
    coupons.clock = Clock.fixed(Instant.parse("2026-11-22T15:59:50Z"), ZoneOffset.UTC);
    String user = user();
    var claim = coupons.claim(user);
    String coupon = (String) claim.coupon().get("couponId");
    assertFalse(coupons.claim(user).created());
    var order = trade.createRecharge(user, "near-midnight", 10010, coupon);
    assertEquals(5000, ((Number) order.get("discountFen")).longValue());
    assertEquals("2026-11-22T16:00:00Z", order.get("payBy"));
    coupons.clock = Clock.fixed(Instant.parse("2026-11-22T16:00:00Z"), ZoneOffset.UTC);
    trade.closeExpired(user);
    assertEquals(
        "CLOSED",
        trade.one("select * from recharge_orders where id=?", order.get("orderId")).get("status"));
    assertEquals("EXPIRED", coupons.list(user).get(0).get("status"));
    assertEquals(
        "COUPON_EXPIRED",
        assertThrows(ApiError.class, () -> coupons.quote(user, coupon, 10010)).code);
    assertEquals("2026-11-23", coupons.daily(user).get("businessDate"));
    assertTrue(coupons.claim(user).created());
  }

  @Test
  void batchAndConcurrentClaims() throws Exception {
    coupons.clock = Clock.fixed(Instant.parse("2031-01-03T00:00:00Z"), ZoneOffset.UTC);
    int contenders = Integer.getInteger("ls.test.coupon.contenders", 120);
    assertTrue(contenders > 100);
    var users = new ArrayList<String>();
    for (int i = 0; i < contenders; i++) users.add(UUID.randomUUID().toString());
    state.db.batchUpdate(
        "insert into accounts values (?,?,?,?)",
        users,
        500,
        (statement, id) -> {
          statement.setString(1, id);
          statement.setString(2, id.substring(0, 32));
          statement.setString(3, "x");
          statement.setString(4, "VIEWER");
        });
    var ready = new CountDownLatch(contenders);
    var start = new CountDownLatch(1);
    var futures = new ArrayList<Future<String>>(contenders);
    var times = new long[contenders];
    ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    try {
      for (int i = 0; i < contenders; i++) {
        int index = i;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  start.await();
                  long started = System.nanoTime();
                  try {
                    coupons.claim(users.get(index));
                    return "ok";
                  } catch (ApiError e) {
                    return e.code;
                  } finally {
                    times[index] = System.nanoTime() - started;
                  }
                }));
      }
      assertTrue(ready.await(20, TimeUnit.SECONDS));
      int success = 0, sold = 0;
      long started = System.nanoTime();
      start.countDown();
      for (var f : futures) {
        String result = f.get(45, TimeUnit.SECONDS);
        if (result.equals("ok")) success++;
        else if (result.equals("COUPON_SOLD_OUT")) sold++;
      }
      long elapsed = System.nanoTime() - started;
      assertEquals(100, success);
      assertEquals(contenders - 100, sold);
      assertEquals(0, coupons.daily(users.get(0)).get("remaining"));
      var date = java.sql.Date.valueOf(coupons.today());
      assertEquals(
          100,
          state.db.queryForObject(
              "select count(distinct user_id) from coupons where business_date=?",
              Integer.class,
              date));
      String winner =
          users.stream().filter(u -> !coupons.list(u).isEmpty()).findFirst().orElseThrow();
      assertFalse(coupons.claim(winner).created());
      coupons.ensureBatch(coupons.today());
      assertEquals(
          100,
          state.db.queryForObject(
              "select claimed from coupon_batches where business_date=?", Integer.class, date));
      Arrays.sort(times);
      System.out.printf(
          Locale.ROOT,
          "Coupon burst at service boundary: contenders=%d claimed=%d soldOut=%d elapsedMs=%.1f"
              + " p95Ms=%.1f%n",
          contenders,
          success,
          sold,
          elapsed / 1_000_000.0,
          times[(int) Math.ceil(contenders * 0.95) - 1] / 1_000_000.0);
    } finally {
      start.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void simulatePaymentOwnerAndReplay() {
    String u = user(), other = user();
    String order = (String) trade.createRecharge(u, "sim", 1000, null).get("orderId");
    String token = UUID.randomUUID().toString();
    state.logins.put(
        token, new State.Login(new State.User(u, "u", "VIEWER"), Instant.now().plusSeconds(60)));
    MockHttpServletRequest q = new MockHttpServletRequest();
    q.setCookies(new jakarta.servlet.http.Cookie("LS_SESSION", token));
    assertEquals("PAID", ((Map<?, ?>) api.simulatePayment(q, order, null)).get("status"));
    assertEquals("PAID", ((Map<?, ?>) api.simulatePayment(q, order, Map.of())).get("status"));
    assertEquals(100, trade.wallet(u));
    String foreign = (String) trade.createRecharge(other, "other", 1000, null).get("orderId");
    assertEquals(
        404, assertThrows(ApiError.class, () -> api.simulatePayment(q, foreign, null)).status);
  }

  @Test
  void concurrentWelcomeAndTransactionRequirements() throws Exception {
    String u = user();
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      var tasks = new ArrayList<Callable<Void>>();
      for (int n = 0; n < 8; n++)
        tasks.add(
            () -> {
              trade.tx.executeWithoutResult(t -> coupons.welcome(u));
              return null;
            });
      for (var f : pool.invokeAll(tasks)) f.get();
      assertEquals(1, coupons.list(u).size());
      String id = (String) coupons.list(u).get(0).get("couponId");
      assertThrows(IllegalStateException.class, () -> coupons.reserve(u, id, 1000, "order"));
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void quoteIsReadOnlyAndExpiredReservationPersistsOnCleanup() {
    coupons.clock = Clock.fixed(Instant.parse("2032-01-04T15:59:55Z"), ZoneOffset.UTC);
    String u = user(), coupon = (String) coupons.claim(u).coupon().get("couponId");
    String order = (String) trade.createRecharge(u, "read-only", 1000, coupon).get("orderId");
    coupons.clock = Clock.fixed(Instant.parse("2032-01-04T16:00:00Z"), ZoneOffset.UTC);
    String token = UUID.randomUUID().toString();
    state.logins.put(
        token, new State.Login(new State.User(u, "u", "VIEWER"), Instant.now().plusSeconds(60)));
    MockHttpServletRequest req = new MockHttpServletRequest();
    req.setCookies(new jakarta.servlet.http.Cookie("LS_SESSION", token));
    api.quote(req, Map.of("originalAmountFen", 1000));
    assertEquals(
        "PENDING_PAYMENT",
        trade.one("select * from recharge_orders where id=?", order).get("status"));
    trade.closeExpired(u);
    assertEquals("EXPIRED", trade.one("select * from coupons where id=?", coupon).get("status"));
  }

  @Test
  void redemptionUsesDecisionTimeNotLaterClockReading() {
    Instant before = Instant.parse("2034-05-10T15:59:59Z");
    coupons.clock = Clock.fixed(before, ZoneOffset.UTC);
    String u = user(), id = (String) coupons.claim(u).coupon().get("couponId");
    String order = (String) trade.createRecharge(u, "decision", 1000, id).get("orderId");
    coupons.clock = Clock.fixed(before.plusSeconds(1), ZoneOffset.UTC);
    trade.tx.executeWithoutResult(
        t -> {
          trade.lock(u);
          coupons.redeem(u, id, order, before);
        });
    assertEquals("REDEEMED", trade.one("select * from coupons where id=?", id).get("status"));
  }
}
