package cn.livestream;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Opt-in; restricted to the dedicated loopback integration database. */
@EnabledIfEnvironmentVariable(named="P21_MYSQL_TEST", matches="1")
class OrderAgentMySqlTest {
 @Test void migrationsAndBoundedRealEvidence() {
  String password=System.getenv("P21_MYSQL_PASSWORD");
  assertNotNull(password);
  String url="jdbc:mysql://127.0.0.1:65520/agent_order?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
  var ds=new DriverManagerDataSource(url,"agent_test",password);
  var db=new JdbcTemplate(ds);
  Integer existing=db.queryForObject("select count(*) from information_schema.tables where table_schema=database()",Integer.class);
  assertEquals(0,existing,"Dedicated schema must be empty before this test");
  Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
  db.update("insert into seckill_orders(id,reservation_id,campaign_id,user_id,amount_fen,currency,entitlement_name,status,created_at,pay_by,ends_at) values('ord','res','campaign','private-user',100,'USD','item','PAID',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))");
  for(int i=0;i<101;i++) db.update("insert into payment_notifications values(?,?,?,100,'USD','SUCCEEDED','OK',UTC_TIMESTAMP(6))","n"+i,"private-provider-"+i,"ord");
  db.update("insert into outbox_events(event_id,event_type,event_version,aggregate_id,occurred_at,payload_json,status,attempts,next_attempt_at) values('evt','seckill.entitlement.requested',1,'ord',UTC_TIMESTAMP(6),'{}','PENDING',0,UTC_TIMESTAMP(6))");
  var tool=new OrderAgentReadTool(db);
  var result=tool.query(Map.of("kind","seckill","orderId","ord"),50,null);
  assertEquals(false,result.get("complete"));
  var item=(Map<?,?>)((List<?>)result.get("items")).get(0);
  assertEquals(false,item.get("complete")); assertEquals(100,((List<?>)item.get("payments")).size());
  assertTrue(result.toString().contains("evt"));
  assertFalse(result.toString().contains("private-user")); assertFalse(result.toString().contains("private-provider"));
 }
}
