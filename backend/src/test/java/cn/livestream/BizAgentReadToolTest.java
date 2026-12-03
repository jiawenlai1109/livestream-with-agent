package cn.livestream;
import static org.junit.jupiter.api.Assertions.*;
import java.util.Map;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
class BizAgentReadToolTest {
  @Test void mysqlIsolatedFixture() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue("1".equals(System.getenv("P20_MYSQL_TEST")));
    var ds = new org.springframework.jdbc.datasource.SingleConnectionDataSource(
        "jdbc:mysql://127.0.0.1:65520/agent_biz?serverTimezone=UTC", "agent_test", "agent_test_local", true);
    var db = new JdbcTemplate(ds);
    var tables = List.of("gift_orders", "wallet_ledger", "anchor_income", "anchor_income_reversals", "recharge_orders", "seckill_orders", "outbox_events", "seckill_refunds");
    for (String table : tables) {
      assertEquals(0, db.queryForObject("select count(*) from information_schema.tables where table_schema=database() and table_name=?", Integer.class, table), "fixture table already exists");
    }
    try { check(db, true); } finally { for (String table : tables) db.execute("drop table if exists " + table); ds.destroy(); }
  }
  @Test void eventWindowsDedupAndReversals() {
    check(new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:p20;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")), false);
  }
  void check(JdbcTemplate db, boolean mysql) {
    db.execute(("create table ") + "gift_orders(id varchar(30),total_coins bigint,created_at timestamp)");
    db.execute(("create table ") + "wallet_ledger(entry_type varchar(30),delta_coins bigint,created_at timestamp)");
    db.execute(("create table ") + "anchor_income(order_id varchar(30),host_id varchar(30),amount_coins bigint,created_at timestamp)");
    db.execute(("create table ") + "anchor_income_reversals(order_id varchar(30),amount_coins bigint,created_at timestamp)");
    db.execute(("create table ") + "recharge_orders(id varchar(30),status varchar(30),payable_fen bigint,created_at timestamp)");
    db.execute(("create table ") + "seckill_orders(id varchar(30),status varchar(30),amount_fen bigint,currency varchar(3),created_at timestamp)");
    db.execute(("create table ") + "outbox_events(aggregate_id varchar(30),event_type varchar(60),occurred_at timestamp)");
    db.execute(("create table ") + "seckill_refunds(status varchar(20),amount_fen bigint,currency varchar(3),confirmed_at timestamp)");
    db.update("insert into gift_orders values('g',100,'2026-01-01 08:00:00')");
    db.update("insert into wallet_ledger values('GIFT_REFUND',150,'2026-01-01 09:00:00')");
    db.update("insert into anchor_income values('i','h',30,'2026-01-01 09:00:00')");
    db.update("insert into anchor_income_reversals values('i',-50,'2026-01-01 09:00:00')");
    db.update("insert into recharge_orders values('r','PAID',200,'2026-01-01 08:00:00')");
    db.update("insert into outbox_events values('r','payment.recharge.succeeded','2026-01-01 08:00:00'),('r','payment.recharge.succeeded','2026-01-01 08:01:00')");
    db.update("insert into seckill_orders values('s','CLOSED',300,'CNY','2026-01-01 08:00:00')");
    db.update("insert into outbox_events values('s','seckill.entitlement.requested','2026-01-01 08:00:00')");
    db.update("insert into seckill_refunds values('REFUNDED',300,'CNY','2026-01-01 11:00:00')");
    var tool = new BizAgentReadTool(db);
    var filters = Map.<String,Object>of("from","2026-01-01T00:00:00Z","to","2026-01-02T00:00:00Z");
    var row = (Map<?,?>)((List<?>)tool.query(filters, 10, null).get("items")).get(0);
    var m = (Map<?,?>)row.get("metrics");
    assertEquals(-50L,m.get("gift_net_coins")); assertEquals(-20L,m.get("host_net_income_coins"));
    assertEquals(1L,m.get("recharge_paid_order_count")); assertEquals(200L,m.get("recharge_paid_fen"));
    assertEquals(0L,m.get("seckill_paid_order_count"));
    assertEquals(true,tool.query(filters, 10, null).get("complete"));
    db.update("insert into recharge_orders values('missing','PAID',500,'2026-01-01 08:00:00')");
    var incomplete = tool.query(filters,10,null);
    assertEquals(false,incomplete.get("complete"));
    var incompleteRow = (Map<?,?>)((List<?>)incomplete.get("items")).get(0);
    assertNull(((Map<?,?>)incompleteRow.get("metrics")).get("recharge_paid_fen"));
    assertThrows(IllegalArgumentException.class, () -> tool.query(filters, 10, "bad"));
  }
}
