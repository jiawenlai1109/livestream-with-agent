package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {"ls.payment-secret=test-secret", "ls.outbox.relay.enabled=false"})
class TradeTest {
  @Autowired TradeService trade;
  @Autowired TradeApi api;
  @Autowired State state;

  String user() {
    String id = UUID.randomUUID().toString();
    state.db.update(
        "insert into accounts values (?,?,?,?)", id, id.substring(0, 32), "x", "VIEWER");
    return id;
  }

  @Test
  void paymentAndGiftAreIdempotentAndAtomic() throws Exception {
    String u = user(),
        host = user(),
        room = UUID.randomUUID().toString(),
        sid = UUID.randomUUID().toString();
    state.db.update(
        "insert into rooms values (?,?,?,?,?,?)", room, host, "room", null, "LIVE", sid);
    var r = trade.createRecharge(u, "r", 1000, null);
    String order = (String) r.get("orderId");
    var p = new TradeService.Payment("n1", "provider1", order, 1000, "CNY", "SUCCEEDED");
    assertEquals("PAID", trade.payment(p).orderStatus());
    assertEquals("PAID", trade.payment(p).orderStatus());
    assertEquals(100, trade.wallet(u));
    var gift = trade.createGift(u, "g", room, sid, "rose", 1, "v1");
    assertEquals(gift, trade.createGift(u, "g", room, sid, "rose", 1, "v1"));
    assertEquals(20, trade.wallet(u));
    assertEquals(
        "IDEMPOTENCY_CONFLICT",
        assertThrows(ApiError.class, () -> trade.createGift(u, "g", room, sid, "rose", 2, "v1"))
            .code);
    assertEquals(
        "INSUFFICIENT_BALANCE",
        assertThrows(ApiError.class, () -> trade.createGift(u, "g2", room, sid, "rose", 1, "v1"))
            .code);
    assertEquals(
        2,
        state.db.queryForObject(
            "select count(*) from wallet_ledger where user_id=?", Integer.class, u));
    assertEquals(
        1,
        state.db.queryForObject(
            "select count(*) from outbox_events where aggregate_id=?", Integer.class, order));
  }

  @Test
  void concurrentSameKeyAndNotificationsNeverDoubleCredit() throws Exception {
    String u = user();
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      var tasks = new ArrayList<Callable<Map<String, Object>>>();
      for (int i = 0; i < 8; i++) tasks.add(() -> trade.createRecharge(u, "same", 1000, null));
      var results = pool.invokeAll(tasks);
      String order = (String) results.get(0).get().get("orderId");
      for (var f : results) assertEquals(order, f.get().get("orderId"));
      var payments = new ArrayList<Callable<TradeService.Outcome>>();
      for (int i = 0; i < 8; i++) {
        final int n = i;
        payments.add(
            () ->
                trade.payment(
                    new TradeService.Payment(
                        "concurrent-" + order + "-" + n,
                        "p-" + order,
                        order,
                        1000,
                        "CNY",
                        "SUCCEEDED")));
      }
      for (var f : pool.invokeAll(payments)) assertEquals("PAID", f.get().orderStatus());
      assertEquals(100, trade.wallet(u));
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void signatureMismatchLateFailureAndExpiry() throws Exception {
    String u = user();
    String order = (String) trade.createRecharge(u, "r2", 1000, null).get("orderId");
    String body =
        "{\"notificationId\":\"sig-n\",\"providerPaymentId\":\"sig-p\",\"orderId\":\""
            + order
            + "\",\"amountFen\":1000,\"currency\":\"CNY\",\"result\":\"SUCCEEDED\"}";
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    assertEquals(
        401, assertThrows(ApiError.class, () -> api.signedPayment("00".repeat(32), bytes)).status);
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec("test-secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    api.signedPayment(HexFormat.of().formatHex(mac.doFinal(bytes)), bytes);
    assertEquals(
        "PAID",
        trade
            .payment(
                new TradeService.Payment("late-" + order, "sig-p", order, 1000, "CNY", "FAILED"))
            .orderStatus());
    String expired = (String) trade.createRecharge(u, "r3", 1000, null).get("orderId");
    state.db.update(
        "update recharge_orders set pay_by=? where id=?",
        java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(1)),
        expired);
    assertEquals(
        "CLOSED",
        trade
            .payment(
                new TradeService.Payment(
                    "expired-" + expired, "expired-" + expired, expired, 1000, "CNY", "SUCCEEDED"))
            .orderStatus());
    assertEquals(100, trade.wallet(u));
  }

  @Test
  void contentionAndOutboxFailureRollback() throws Exception {
    String u = user(),
        host = user(),
        room = UUID.randomUUID().toString(),
        sid = UUID.randomUUID().toString();
    state.db.update(
        "insert into rooms values (?,?,?,?,?,?)", room, host, "room", null, "LIVE", sid);
    String order = (String) trade.createRecharge(u, "fund", 1000, null).get("orderId");
    trade.payment(
        new TradeService.Payment(
            "fund-" + order, "fund-" + order, order, 1000, "CNY", "SUCCEEDED"));
    var broken =
        new TradeService(
            state,
            trade.tx,
            e -> {
              throw new IllegalStateException("injected outbox failure");
            },
            trade.coupons);
    assertThrows(
        IllegalStateException.class,
        () -> broken.createGift(u, "rollback", room, sid, "rose", 1, "v1"));
    assertEquals(100, trade.wallet(u));
    assertEquals(
        0,
        state.db.queryForObject(
            "select count(*) from gift_orders where user_id=?", Integer.class, u));
    assertEquals(
        "PRICE_CHANGED",
        assertThrows(
                ApiError.class, () -> trade.createGift(u, "bad-price", room, sid, "rose", 1, "old"))
            .code);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      var futures =
          pool.invokeAll(
              List.of(
                  () -> {
                    try {
                      trade.createGift(u, "rollback", room, sid, "rose", 1, "v1");
                      return "ok";
                    } catch (ApiError e) {
                      return e.code;
                    }
                  },
                  () -> {
                    try {
                      trade.createGift(u, "other", room, sid, "rose", 1, "v1");
                      return "ok";
                    } catch (ApiError e) {
                      return e.code;
                    }
                  }));
      assertEquals(
          Set.of("ok", "INSUFFICIENT_BALANCE"), Set.of(futures.get(0).get(), futures.get(1).get()));
      assertEquals(20, trade.wallet(u));
      assertEquals(
          1,
          state.db.queryForObject(
              "select count(*) from gift_orders where user_id=?", Integer.class, u));
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void mismatchAndObjectAuthorization() {
    String a = user(),
        b = user(),
        order = (String) trade.createRecharge(a, "x", 1000, null).get("orderId");
    assertEquals(
        "PAYMENT_MISMATCH",
        trade
            .payment(
                new TradeService.Payment(
                    "m-" + order, "m-" + order, order, 999, "CNY", "SUCCEEDED"))
            .code());
    assertEquals(0, trade.wallet(a));
    String token = UUID.randomUUID().toString();
    state.logins.put(
        token,
        new State.Login(new State.User(b, "b", "VIEWER"), java.time.Instant.now().plusSeconds(60)));
    var request = new org.springframework.mock.web.MockHttpServletRequest();
    request.setCookies(new jakarta.servlet.http.Cookie("LS_SESSION", token));
    assertEquals(404, assertThrows(ApiError.class, () -> api.rechargeById(request, order)).status);
  }

  @Test
  void distinctOrderPaymentsAndCaseSensitiveKeys() throws Exception {
    String u = user();
    String a = (String) trade.createRecharge(u, "Case", 1000, null).get("orderId");
    String b = (String) trade.createRecharge(u, "case", 1000, null).get("orderId");
    assertNotEquals(a, b);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      var tasks =
          List.<Callable<TradeService.Outcome>>of(
              () ->
                  trade.payment(
                      new TradeService.Payment("N-" + a, "P-" + a, a, 1000, "CNY", "SUCCEEDED")),
              () ->
                  trade.payment(
                      new TradeService.Payment("N-" + b, "P-" + b, b, 1000, "CNY", "SUCCEEDED")));
      for (var f : pool.invokeAll(tasks)) assertEquals("PAID", f.get().orderStatus());
      assertEquals(200, trade.wallet(u));
    } finally {
      pool.shutdownNow();
    }
  }
}
