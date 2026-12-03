package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Opt-in and restricted to the disposable dedicated loopback schema. */
@EnabledIfEnvironmentVariable(named="P23_MYSQL_TEST",matches="1")
class MqAgentMySqlTest {
  @Test void realSchemaEvidenceAndPreview() {
    String password=System.getenv("P23_MYSQL_PASSWORD"); assertNotNull(password);
    String port=System.getenv().getOrDefault("P23_MYSQL_PORT","65520");
    assertTrue(port.matches("[0-9]{1,5}") && Integer.parseInt(port)>0 && Integer.parseInt(port)<=65535,"Invalid loopback port");
    var ds=new DriverManagerDataSource("jdbc:mysql://127.0.0.1:"+port+"/agent_mq?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true","agent_test",password);
    var db=new JdbcTemplate(ds);
    assertEquals(0,db.queryForObject("select count(*) from information_schema.tables where table_schema=database()",Integer.class),"Dedicated schema must be empty");
    Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
    db.update("insert into seckill_orders(id,reservation_id,campaign_id,user_id,amount_fen,currency,entitlement_name,status,created_at,pay_by,ends_at) values('ord','res','campaign','private-user',100,'CNY','item','PAID',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))");
    String payload="{\"orderId\":\"ord\",\"reservationId\":\"res\",\"campaignId\":\"campaign\",\"userId\":\"private-user\",\"entitlementName\":\"item\"}";
    db.update("insert into outbox_events(event_id,event_type,event_version,aggregate_id,occurred_at,payload_json,status,attempts,next_attempt_at) values('evt','seckill.entitlement.requested',1,'ord',UTC_TIMESTAMP(6),?,'DEAD',8,UTC_TIMESTAMP(6))",payload);
    db.update("insert into outbox_consumer_failures values('orphan','some.event',5,'private error',UTC_TIMESTAMP(6))");
    var p=new MqAgentTools.Preview(db).query(Map.of("eventId","evt"),20,null);
    assertTrue(p.toString().contains("ELIGIBLE")); assertFalse(p.toString().contains("private-user"));
    var issues=new MqAgentTools.Issues(db).query(Map.of("kind","CONSUMER"),20,null);
    assertTrue(issues.toString().contains("orphan")); assertFalse(issues.toString().contains("private error"));
  }
}
