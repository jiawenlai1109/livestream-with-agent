package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"ls.messaging.enabled=false", "ls.campaign.expiry-delay-ms=3600000"})
class CampaignTest {
  @Autowired CampaignService service;
  @Autowired JdbcTemplate db;
  @Autowired TransactionTemplate tx;
  @Autowired CampaignApi api;
  Instant at;
  String campaign;

  String user() {
    String id = UUID.randomUUID().toString();
    db.update("insert into accounts values (?,?,?,?)", id, id.replace("-", ""), "hash", "VIEWER");
    return id;
  }

  String create(long stock) {
    return (String)
        service
            .create("sale", "badge", 990, at.minusSeconds(60), at.plusSeconds(600), stock)
            .get("campaignId");
  }

  @BeforeEach
  void setup() {
    at = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    service.clock = Clock.fixed(at, ZoneOffset.UTC);
    campaign = create(1);
    service.action(campaign, "publish");
  }

  @AfterEach
  void reset() {
    service.clock = Clock.systemUTC();
  }

  @Test
  void retryReleaseAndPermanentEligibility() {
    String user = user();
    var first = service.attempt(user, campaign, "key-1");
    assertTrue(first.created());
    assertFalse(service.attempt(user, campaign, "key-1").created());
    assertEquals(
        1,
        db.queryForObject(
            "select count(*) from outbox_events where aggregate_id=?",
            Integer.class,
            first.body().get("reservationId")));
    String reservation = (String) first.body().get("reservationId");
    assertTrue(tx.execute(st -> service.release(reservation)).booleanValue());
    assertFalse(tx.execute(st -> service.release(reservation)).booleanValue());
    assertEquals("EXPIRED", service.query(user, campaign, "key-1").get("status"));
    assertEquals(
        "PURCHASE_LIMIT_REACHED",
        assertThrows(ApiError.class, () -> service.attempt(user, campaign, "key-2")).code);
    assertEquals(
        1L,
        db.queryForObject(
            "select available_stock from campaigns where id=?", Long.class, campaign));
    String other = create(1);
    service.action(other, "publish");
    assertEquals(
        "IDEMPOTENCY_CONFLICT",
        assertThrows(ApiError.class, () -> service.attempt(user, other, "key-1")).code);
    assertTrue(service.attempt(user, other, "KEY-1").created());
  }

  @Test
  void pauseExpiryAndOrderedProtection() {
    String first = user(), second = user();
    String id = (String) service.attempt(first, campaign, "a").body().get("reservationId");
    service.action(campaign, "pause");
    assertEquals(
        "CAMPAIGN_PAUSED",
        assertThrows(ApiError.class, () -> service.attempt(second, campaign, "b")).code);
    assertTrue(
        tx.execute(
                st -> {
                  service.lock(id);
                  return service.markOrdered(id, "order-1");
                })
            .booleanValue());
    service.clock = Clock.fixed(at.plusSeconds(121), ZoneOffset.UTC);
    service.expireReservations();
    assertEquals("ORDER_CREATED", service.query(first, campaign, "a").get("status"));
    assertTrue(tx.execute(st -> service.consume(id)).booleanValue());
    assertFalse(tx.execute(st -> service.release(id)).booleanValue());
    assertEquals(
        0L,
        db.queryForObject(
            "select available_stock from campaigns where id=?", Long.class, campaign));
  }

  @Test
  void expiredReservationCannotBeOrdered() {
    String u = user(), id = (String) service.attempt(u, campaign, "c").body().get("reservationId");
    service.clock = Clock.fixed(at.plusSeconds(120), ZoneOffset.UTC);
    assertEquals("EXPIRED", service.query(u, campaign, "c").get("status"));
    assertFalse(
        tx.execute(
                st -> {
                  service.lock(id);
                  return service.markOrdered(id, "order-2");
                })
            .booleanValue());
    service.expireReservations();
    service.expireReservations();
    assertEquals("EXPIRED", service.query(u, campaign, "c").get("status"));
    assertEquals(
        1L,
        db.queryForObject(
            "select available_stock from campaigns where id=?", Long.class, campaign));
  }

  @Test
  void outboxFailureRollsBackStockAndEligibility() {
    String u = user();
    var failing =
        new CampaignService(
            service.s,
            tx,
            event -> {
              throw new IllegalStateException("injected");
            });
    failing.clock = service.clock;
    assertThrows(IllegalStateException.class, () -> failing.attempt(u, campaign, "failed"));
    assertEquals(
        1L,
        db.queryForObject(
            "select available_stock from campaigns where id=?", Long.class, campaign));
    assertEquals(
        0,
        db.queryForObject(
            "select count(*) from campaign_reservations where campaign_id=?",
            Integer.class,
            campaign));
    assertTrue(service.attempt(u, campaign, "failed").created());
  }

  @Test
  void operationInputAndRateLimit() {
    String id = user();
    db.update("update accounts set role_name='OPERATOR' where id=?", id);
    String token = UUID.randomUUID().toString();
    service.s.remember(
        token, new State.User(id, id, "OPERATOR"), Instant.now().plusSeconds(600));
    var request = new MockHttpServletRequest();
    request.setCookies(new jakarta.servlet.http.Cookie("LS_SESSION", token));
    var input = new HashMap<String, Object>();
    input.put("title", "sale");
    input.put("entitlementName", "badge");
    input.put("amountFen", 10_000_001);
    input.put("startsAt", at.toString());
    input.put("endsAt", at.plusSeconds(60).toString());
    input.put("totalStock", 1);
    assertEquals(400, assertThrows(ApiError.class, () -> api.create(input, request)).status);
    input.put("amountFen", 990);
    input.put("endsAt", "2040-01-01T00:00:00Z");
    assertEquals(400, assertThrows(ApiError.class, () -> api.create(input, request)).status);
    String rateUser = UUID.randomUUID().toString();
    for (int i = 0; i < 20; i++) api.limit(rateUser);
    assertEquals("RATE_LIMITED", assertThrows(ApiError.class, () -> api.limit(rateUser)).code);
    service.s.revoke(token);
  }

  @Test
  void redisFailureFallsBackAndRejectionDoesNotFallBack() {
    var fallback =
        new CampaignRateLimiter(
            user -> {
              throw new IllegalStateException("offline");
            });
    for (int i = 0; i < 20; i++) fallback.limit("user");
    assertEquals("RATE_LIMITED", assertThrows(ApiError.class, () -> fallback.limit("user")).code);
    var rejecting = new CampaignRateLimiter(user -> false);
    assertEquals("RATE_LIMITED", assertThrows(ApiError.class, () -> rejecting.limit("user")).code);
    var allowing = new CampaignRateLimiter(user -> true);
    for (int i = 0; i < 30; i++) allowing.limit("user");
  }

  @Test
  void publicCacheIsEvictedAfterPublishedAction() {
    class MemoryCache implements CampaignPublicCache {
      String value;

      public String get() {
        return value;
      }

      public void put(String text) {
        value = text;
      }

      public void evict() {
        value = null;
      }
    }
    var cache = new MemoryCache();
    var reader = new CampaignPublicReader(service, cache);
    var localApi = new CampaignApi(service, service.s, api.rateLimiter, reader, api.audit);
    String draft = create(1);
    reader.list();
    assertFalse(cache.value.contains(draft));
    String id = user(), token = UUID.randomUUID().toString();
    db.update("update accounts set role_name='OPERATOR' where id=?", id);
    service.s.remember(
        token, new State.User(id, id, "OPERATOR"), Instant.now().plusSeconds(600));
    var request = new MockHttpServletRequest();
    request.setCookies(new jakarta.servlet.http.Cookie("LS_SESSION", token));
    localApi.action(draft, "publish", Map.of(), request);
    assertNull(cache.value);
    reader.list();
    assertTrue(cache.value.contains(draft));
    service.s.revoke(token);
  }

  @Test
  void concurrentReservationsNeverOversell() throws Exception {
    List<String> users = new ArrayList<>();
    for (int i = 0; i < 12; i++) users.add(user());
    var pool = Executors.newFixedThreadPool(12);
    var gate = new CountDownLatch(1);
    try {
      var futures = new ArrayList<Future<Boolean>>();
      for (String u : users)
        futures.add(
            pool.submit(
                () -> {
                  gate.await();
                  try {
                    service.attempt(u, campaign, "race");
                    return true;
                  } catch (ApiError e) {
                    assertEquals("SOLD_OUT", e.code);
                    return false;
                  }
                }));
      gate.countDown();
      int successes = 0;
      for (var f : futures) if (f.get(30, TimeUnit.SECONDS)) successes++;
      assertEquals(1, successes);
      assertEquals(
          0L,
          db.queryForObject(
              "select available_stock from campaigns where id=?", Long.class, campaign));
      assertEquals(
          1,
          db.queryForObject(
              "select count(*) from campaign_reservations where campaign_id=?",
              Integer.class,
              campaign));
    } finally {
      pool.shutdownNow();
    }
  }
}
