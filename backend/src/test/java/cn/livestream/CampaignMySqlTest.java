package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Run only against an isolated MySQL test database; never against production data. */
@EnabledIfEnvironmentVariable(named = "LS_TEST_MYSQL_URL", matches = ".+")
@SpringBootTest(properties = {"ls.messaging.enabled=false", "ls.campaign.expiry-delay-ms=3600000"})
class CampaignMySqlTest {
  @DynamicPropertySource
  static void database(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url", () -> System.getenv("LS_TEST_MYSQL_URL"));
    r.add("spring.datasource.username", () -> System.getenv("LS_TEST_MYSQL_USER"));
    r.add("spring.datasource.password", () -> System.getenv("LS_TEST_MYSQL_PASSWORD"));
    r.add("spring.datasource.hikari.maximum-pool-size", () -> "10");
  }

  @Autowired CampaignService service;
  @Autowired JdbcTemplate db;

  @Test
  void thousandAccountsCompeteForHundred() throws Exception {
    Instant at = Instant.now();
    String campaign =
        (String)
            service
                .create("load test", "badge", 990, at.minusSeconds(60), at.plusSeconds(600), 100)
                .get("campaignId");
    service.action(campaign, "publish");
    List<String> users = new ArrayList<>();
    for (int i = 0; i < 1000; i++) {
      String id = UUID.randomUUID().toString();
      db.update("insert into accounts values (?,?,?,?)", id, id.replace("-", ""), "hash", "VIEWER");
      users.add(id);
    }
    var start = new CountDownLatch(1);
    long started = System.nanoTime();
    int claimed = 0, soldOut = 0;
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<String>> results = new ArrayList<>();
      for (String user : users) {
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  try {
                    service.attempt(user, campaign, "race");
                    return "CLAIMED";
                  } catch (ApiError e) {
                    return e.code;
                  }
                }));
      }
      start.countDown();
      for (var result : results) {
        String value = result.get(180, TimeUnit.SECONDS);
        if (value.equals("CLAIMED")) claimed++;
        else if (value.equals("SOLD_OUT")) soldOut++;
        else fail("Unexpected result: " + value);
      }
    }
    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    long available =
        db.queryForObject("select available_stock from campaigns where id=?", Long.class, campaign);
    int active =
        db.queryForObject(
            "select count(*) from campaign_reservations where campaign_id=? and state in"
                + " ('RESERVED','ORDERED')",
            Integer.class,
            campaign);
    int consumed =
        db.queryForObject(
            "select count(*) from campaign_reservations where campaign_id=? and state='CONSUMED'",
            Integer.class,
            campaign);
    System.out.printf(
        "campaign=%s claimed=%d soldOut=%d available=%d active=%d consumed=%d elapsedMs=%d%n",
        campaign, claimed, soldOut, available, active, consumed, elapsed);
    assertEquals(100, claimed);
    assertEquals(900, soldOut);
    assertEquals(100, available + active + consumed);
    assertEquals(
        100,
        db.queryForObject(
            "select count(distinct user_id) from campaign_reservations where campaign_id=?",
            Integer.class,
            campaign));
  }
}
