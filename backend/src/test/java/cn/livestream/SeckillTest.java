package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"ls.payment-secret=test-secret", "ls.outbox.relay.enabled=false"})
class SeckillTest {
  @Autowired State state;
  @Autowired CampaignService campaign;
  @Autowired CouponService coupons;
  @Autowired SeckillService seckill;
  @Autowired TransactionTemplate tx;
  Clock originalCampaign, originalCoupon;
  Instant start = Instant.parse("2030-01-01T00:00:00Z");

  void at(Instant instant) {
    campaign.clock = Clock.fixed(instant, ZoneOffset.UTC);
    coupons.clock = Clock.fixed(instant, ZoneOffset.UTC);
  }

  @BeforeEach
  void setup() {
    originalCampaign = campaign.clock;
    originalCoupon = coupons.clock;
    at(start);
  }

  @AfterEach
  void cleanup() {
    campaign.clock = originalCampaign;
    coupons.clock = originalCoupon;
  }

  String[] order(long endsSeconds) {
    String user = UUID.randomUUID().toString();
    state.db.update(
        "insert into accounts values (?,?,?,?)", user, user.substring(0, 32), "x", "VIEWER");
    var c =
        campaign.create(
            "sale", "badge", 990, start.minusSeconds(1), start.plusSeconds(endsSeconds), 1);
    String campaignId = (String) c.get("campaignId");
    campaign.action(campaignId, "publish");
    String reservation =
        (String) campaign.attempt(user, campaignId, "a").body().get("reservationId");
    tx.executeWithoutResult(s -> seckill.createOrder(reservation));
    String id =
        state.db.queryForObject(
            "select id from seckill_orders where reservation_id=?", String.class, reservation);
    return new String[] {id, reservation, campaignId};
  }

  TradeService.Payment payment(String order, String notification, String provider) {
    return new TradeService.Payment(notification, provider, order, 990, "CNY", "SUCCEEDED");
  }

  int count(String table, String column, String value) {
    return state.db.queryForObject(
        "select count(*) from " + table + " where " + column + "=?", Integer.class, value);
  }

  @Test
  void repeatedPaymentAndEntitlementAreIdempotent() {
    var x = order(3600);
    var p = payment(x[0], "n-" + x[0], "p-" + x[0]);
    assertEquals("PAID", seckill.payment(p).orderStatus());
    assertEquals("PAID", seckill.payment(p).orderStatus());
    tx.executeWithoutResult(s -> seckill.grant(x[0]));
    tx.executeWithoutResult(s -> seckill.grant(x[0]));
    assertEquals(1, count("seckill_entitlements", "order_id", x[0]));
    assertEquals(
        "CONSUMED",
        state.db.queryForObject(
            "select state from campaign_reservations where id=?", String.class, x[1]));
    assertEquals(1, count("outbox_events", "aggregate_id", x[0]));
    seckill.closeExpired(x[0]);
    assertEquals("PAID", seckill.row(x[0], false).get("status"));
  }

  @Test
  void paymentWinsWhileExpiryWaitsForReservationLock() throws Exception {
    var x = order(3600);
    var paymentLocked = new CountDownLatch(1);
    var releasePayment = new CountDownLatch(1);
    var expiryStarted = new CountDownLatch(1);
    coupons.clock = new Clock() {
      @Override public ZoneId getZone() { return ZoneOffset.UTC; }
      @Override public Clock withZone(ZoneId zone) { return this; }
      @Override public Instant instant() {
        if (Thread.currentThread().getName().equals("seckill-payment-race")) {
          paymentLocked.countDown();
          try {
            if (!releasePayment.await(10, TimeUnit.SECONDS))
              throw new IllegalStateException("Payment gate timed out");
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
          }
          return start.plusSeconds(900).minusNanos(1000);
        }
        return start.plusSeconds(900);
      }
    };
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<TradeService.Outcome> paid = pool.submit(() -> {
        Thread.currentThread().setName("seckill-payment-race");
        return seckill.payment(payment(x[0], "race-n-" + x[0], "race-p-" + x[0]));
      });
      assertTrue(paymentLocked.await(10, TimeUnit.SECONDS), "payment did not reach locked decision");
      Future<?> closed = pool.submit(() -> {
        expiryStarted.countDown();
        seckill.closeExpired(x[0]);
      });
      assertTrue(expiryStarted.await(10, TimeUnit.SECONDS), "expiry did not start");
      assertThrows(TimeoutException.class, () -> closed.get(200, TimeUnit.MILLISECONDS),
          "expiry should wait for the payment transaction");
      releasePayment.countDown();
      assertEquals("PAID", paid.get(10, TimeUnit.SECONDS).orderStatus());
      closed.get(10, TimeUnit.SECONDS);
      assertEquals("PAID", seckill.row(x[0], false).get("status"));
      assertEquals("CONSUMED", state.db.queryForObject(
          "select state from campaign_reservations where id=?", String.class, x[1]));
      assertEquals(0L, state.db.queryForObject(
          "select available_stock from campaigns where id=?", Long.class, x[2]));
      tx.executeWithoutResult(s -> seckill.grant(x[0]));
      tx.executeWithoutResult(s -> seckill.grant(x[0]));
      assertEquals(1, count("seckill_entitlements", "order_id", x[0]));
    } finally {
      releasePayment.countDown();
      pool.shutdownNow();
      assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  @Test
  void deadlineAndLatePaymentProduceOneRefund() {
    var x = order(3600);
    at(start.plusSeconds(900));
    seckill.closeExpired(x[0]);
    var p = payment(x[0], "n-" + x[0], "p-" + x[0]);
    assertEquals("CLOSED", seckill.payment(p).orderStatus());
    seckill.payment(p);
    assertEquals(1, count("seckill_refunds", "order_id", x[0]));
    String refund =
        state.db.queryForObject(
            "select id from seckill_refunds where order_id=?", String.class, x[0]);
    seckill.processRefund(refund);
    assertEquals(
        "SUBMITTED",
        state.db.queryForObject(
            "select status from seckill_refunds where id=?", String.class, refund));
    seckill.processRefund(refund);
    seckill.processRefund(refund);
    assertEquals(1, count("seckill_channel_refunds", "refund_id", refund));
    assertEquals(
        "REFUNDED",
        state.db.queryForObject(
            "select status from seckill_refunds where id=?", String.class, refund));
    assertEquals(0, count("seckill_entitlements", "order_id", x[0]));
    assertEquals(
        "RELEASED",
        state.db.queryForObject(
            "select state from campaign_reservations where id=?", String.class, x[1]));
  }

  @Test
  void unknownChannelIsBoundedAndLastTickSucceeds() {
    var first = order(3600);
    seckill.channelResult(first[0], "UNKNOWN", null);
    at(start.plusSeconds(900));
    seckill.closeExpired(first[0]);
    assertEquals("PENDING_PAYMENT", seckill.row(first[0], false).get("status"));
    assertEquals("UNKNOWN", seckill.row(first[0], false).get("review_status"));
    at(start.plusSeconds(1200));
    seckill.closeExpired(first[0]);
    assertEquals("CLOSED", seckill.row(first[0], false).get("status"));
    assertEquals("NEEDS_MANUAL", seckill.row(first[0], false).get("review_status"));
    at(start);
    var queried = order(3600);
    seckill.channelResult(queried[0], "UNKNOWN", null);
    at(start.plusSeconds(900));
    seckill.closeExpired(queried[0]);
    seckill.channelResult(queried[0], "SUCCEEDED", "channel-" + queried[0]);
    seckill.closeExpired(queried[0]);
    assertEquals("CLOSED", seckill.row(queried[0], false).get("status"));
    assertEquals(1, count("seckill_refunds", "order_id", queried[0]));
    at(start);
    var second = order(3600);
    at(start.plusSeconds(900).minusNanos(1000));
    assertEquals(
        "PAID",
        seckill.payment(payment(second[0], "n-" + second[0], "p-" + second[0])).orderStatus());
  }

  @Test
  void lateReservationEventNeverCreatesOrder() {
    String user = UUID.randomUUID().toString();
    state.db.update(
        "insert into accounts values (?,?,?,?)", user, user.substring(0, 32), "x", "VIEWER");
    String c =
        (String)
            campaign
                .create("sale", "badge", 990, start.minusSeconds(1), start.plusSeconds(3600), 1)
                .get("campaignId");
    campaign.action(c, "publish");
    String reservation = (String) campaign.attempt(user, c, "a").body().get("reservationId");
    at(start.plusSeconds(120));
    tx.executeWithoutResult(s -> seckill.createOrder(reservation));
    tx.executeWithoutResult(s -> seckill.createOrder(reservation));
    assertEquals(0, count("seckill_orders", "reservation_id", reservation));
    assertEquals(
        "RELEASED",
        state.db.queryForObject(
            "select state from campaign_reservations where id=?", String.class, reservation));
  }
}
