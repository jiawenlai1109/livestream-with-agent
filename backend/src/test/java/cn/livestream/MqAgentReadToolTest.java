package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class MqAgentReadToolTest {
  @Test void verifiesOriginalAndPreconditionsWithoutWriting() {
    var ds=new DriverManagerDataSource("jdbc:h2:mem:mq23;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    var db=new JdbcTemplate(ds);
    db.execute("create table outbox_events(event_id varchar(100) primary key,event_type varchar(100),event_version int,aggregate_id varchar(100),occurred_at timestamp,payload_json text,status varchar(20),attempts int,next_attempt_at timestamp,lease_until timestamp,sent_at timestamp)");
    db.execute("create table outbox_inbox(event_id varchar(100),consumed_at timestamp)");
    db.execute("create table outbox_consumer_failures(event_id varchar(100),attempts int,updated_at timestamp)");
    db.execute("create table compensation_tasks(event_id varchar(100),status varchar(20),attempts int,next_attempt_at timestamp)");
    db.execute("create table seckill_orders(id varchar(36),status varchar(30),campaign_id varchar(36),reservation_id varchar(36),user_id varchar(36),entitlement_name varchar(200))");
    db.execute("create table seckill_entitlements(order_id varchar(36))");
    db.update("insert into seckill_orders values ('order1','PAID','c','r','u','item')");
    String payload="{\"orderId\":\"order1\",\"campaignId\":\"c\",\"reservationId\":\"r\",\"userId\":\"u\",\"entitlementName\":\"item\"}";
    db.update("insert into outbox_events values ('e1','seckill.entitlement.requested',1,'order1',CURRENT_TIMESTAMP,?,'DEAD',8,CURRENT_TIMESTAMP,null,null)",payload);
    var p=new MqAgentTools.Preview(db);
    assertEquals("ELIGIBLE", state(p,"e1"));
    var trace=new MqAgentTools.Trace(db).query(Map.of("eventId","e1"),20,null).toString();
    assertFalse(trace.contains(payload)); assertFalse(trace.contains("user_id"));
    db.update("update outbox_events set status='PENDING' where event_id='e1'"); assertEquals("ALREADY_QUEUED",state(p,"e1"));
    db.update("insert into seckill_entitlements values ('order1')"); assertEquals("ALREADY_APPLIED",state(p,"e1"));
    db.update("delete from seckill_entitlements"); db.update("update outbox_events set payload_json='{}' where event_id='e1'"); assertEquals("INVALID_OR_UNSUPPORTED",state(p,"e1"));
    assertEquals("NO_ORIGINAL",state(p,"missing"));
    assertThrows(IllegalArgumentException.class,()->p.query(Map.of("eventId","e1","sql","x"),20,null));
    assertEquals("PENDING",db.queryForObject("select status from outbox_events where event_id='e1'",String.class));
  }
  @SuppressWarnings("unchecked") String state(MqAgentTools.Preview p,String id){return (String)((Map<String,Object>)((List<?>)p.query(Map.of("eventId",id),20,null).get("items")).get(0)).get("state");}
}
