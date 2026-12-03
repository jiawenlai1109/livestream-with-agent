package cn.livestream;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
class OrderAgentReadToolTest {
 @Test void readsPaidOrderAndExpiredReservationWithoutPrivateFields() {
  var db=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:p21;MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
  db.execute("create table seckill_orders(id varchar(36),status varchar(30),amount_fen bigint,currency varchar(3),created_at timestamp,pay_by timestamp,ends_at timestamp,review_status varchar(30))");
  db.execute("create table payment_notifications(notification_id varchar(100),order_id varchar(36),amount_fen bigint,currency varchar(3),result varchar(20),outcome varchar(30),created_at timestamp)");
  db.execute("create table campaign_reservations(id varchar(36),order_id varchar(36),state varchar(20),reserved_at timestamp,reserve_by timestamp)");
  db.execute("create table seckill_entitlements(order_id varchar(36),created_at timestamp)");
  db.execute("create table seckill_refunds(id varchar(36),order_id varchar(36),amount_fen bigint,currency varchar(3),status varchar(20),created_at timestamp,confirmed_at timestamp)");
  db.execute("create table outbox_events(event_id varchar(100),aggregate_id varchar(100),event_type varchar(100),status varchar(20),attempts int,occurred_at timestamp,sent_at timestamp)");
  db.execute("create table outbox_inbox(event_id varchar(100),consumed_at timestamp)");
  db.execute("create table outbox_consumer_failures(event_id varchar(100),attempts int)");
  db.update("insert into seckill_orders values('o','PAID',100,'CNY','2026-01-01 12:00:00','2026-01-01 13:00:00','2026-01-01 14:00:00',null)");
  db.update("insert into payment_notifications values('n','o',100,'CNY','SUCCEEDED','OK','2026-01-01 12:01:00')");
  db.update("insert into campaign_reservations values('secret',null,'RESERVED','2026-01-01 12:00:00','2026-01-01 13:00:00')");
  var tool=new OrderAgentReadTool(db);
  var filters=Map.<String,Object>of("kind","seckill","from","2026-01-01T00:00:00Z","to","2026-01-02T00:00:00Z");
  var result=tool.query(filters,2,null);
  assertEquals(true,result.get("complete")); assertEquals(2,((List<?>)result.get("items")).size());
  assertTrue(result.toString().contains("secret"));
  assertEquals(false,tool.query(filters,1,null).get("complete"));
  assertThrows(IllegalArgumentException.class,()->tool.query(Map.of("kind","seckill","orderId","x' OR 1=1"),1,null));
 }
}

