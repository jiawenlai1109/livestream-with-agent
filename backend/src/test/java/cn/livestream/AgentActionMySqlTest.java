package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs only against an empty, disposable loopback MySQL schema. */
@EnabledIfEnvironmentVariable(named="AGENT_P40_MYSQL",matches="1")
class AgentActionMySqlTest {
 @Test void transactionGuardsAndConcurrentReceipts() throws Exception {
  String port=System.getenv("AGENT_P40_PORT"); assertTrue(port.matches("[0-9]{1,5}"));
  var ds=new DriverManagerDataSource("jdbc:mysql://127.0.0.1:"+port+"/agent_p40?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true","agent_test",System.getenv("AGENT_P40_PASSWORD"));
  var db=new JdbcTemplate(ds); assertEquals(0,db.queryForObject("select count(*) from information_schema.tables where table_schema=database()",Integer.class));
  Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
  db.update("insert into accounts values ('owner','owner','hash','OPERATOR'),('admin','admin','hash','ADMIN'),('other','other','hash','OPERATOR')");
  var owner=new State.User("owner","owner","OPERATOR");var admin=new State.User("admin","admin","ADMIN");var other=new State.User("other","other","OPERATOR");
  var state=new State(db);var audit=new OperationsAudit(state);var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  var control=new AgentControlService(db,List.of(),"runtime-secret");var preview=new MqAgentTools.Preview(db);
  var actions=new AgentActionService(db,state,control,preview,new DeliveryRecovery(state,tx,audit,120),audit,"executor-secret","runtime-secret");
  assertThrows(ApiError.class,()->actions.executor("Bearer runtime-secret"));actions.executor("Bearer executor-secret");
  db.update("insert into seckill_orders(id,reservation_id,campaign_id,user_id,amount_fen,currency,entitlement_name,status,created_at,pay_by,ends_at) values('ord','res','campaign','user',100,'CNY','item','PAID',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))");
  String payload="{\"orderId\":\"ord\",\"reservationId\":\"res\",\"campaignId\":\"campaign\",\"userId\":\"user\",\"entitlementName\":\"item\"}";
  db.update("insert into outbox_events(event_id,event_type,event_version,aggregate_id,occurred_at,payload_json,status,attempts,next_attempt_at) values('evt','seckill.entitlement.requested',1,'ord',UTC_TIMESTAMP(6),?,'DEAD',8,UTC_TIMESTAMP(6))",payload);
  var task=tx.execute(s->control.create(owner,Map.of("clientRequestId","test","prompt","diagnose","domain","MQ","filters",Map.of("eventId","evt"))));
  @SuppressWarnings("unchecked") var item=((List<Map<String,Object>>)preview.query(Map.of("eventId","evt"),1,null).get("items")).get(0);
  var request=Map.<String,Object>of("taskId",task.get("taskId"),"eventId","evt","previewFingerprint",item.get("preview_fingerprint"));
  assertThrows(ApiError.class,()->tx.execute(s->actions.apply(other,request)));
  var action=tx.execute(s->actions.apply(owner,request));String id=(String)action.get("actionId");
  assertEquals(id,tx.execute(s->actions.apply(owner,request)).get("actionId"));
  tx.execute(s->actions.submit(id,owner,Map.of("expectedVersion",1,"content","synthetic test")));
  assertThrows(ApiError.class,()->tx.execute(s->actions.execute(id)));
  assertThrows(ApiError.class,()->tx.execute(s->actions.decide(id,owner,Map.of("expectedVersion",2,"decision","APPROVE","reason","test review"))));
  assertThrows(ApiError.class,()->tx.execute(s->actions.decide(id,other,Map.of("expectedVersion",2,"decision","APPROVE","reason","test review"))));
  tx.execute(s->actions.decide(id,admin,Map.of("expectedVersion",2,"decision","APPROVE","reason","test review")));
  db.update("update agent_actions set expires_at=UTC_TIMESTAMP()-interval 1 second where id=?",id);
  tx.execute(s->actions.submit(id,owner,Map.of("expectedVersion",1,"content","synthetic test")));
  assertEquals("EXPIRED",tx.execute(s->actions.execute(id)).get("status"));
  db.update("update agent_actions set status='APPROVED',expires_at=UTC_TIMESTAMP()+interval 10 minute where id=?",id);
  db.update("update seckill_orders set status='REFUNDED' where id='ord'");
  tx.execute(s->actions.submit(id,owner,Map.of("expectedVersion",1,"content","synthetic test")));
  assertEquals("INVALIDATED",tx.execute(s->actions.execute(id)).get("status"));
  db.update("update agent_actions set status='APPROVED' where id=?",id);
  db.update("update seckill_orders set status='PAID' where id='ord'");
  var gate=new CountDownLatch(1);
  try(var pool=Executors.newFixedThreadPool(2)) {
    var a=pool.submit(()->{gate.await();return tx.execute(s->actions.execute(id));});
    var b=pool.submit(()->{gate.await();return tx.execute(s->actions.execute(id));});
    gate.countDown();assertTrue(a.get(10,TimeUnit.SECONDS).get("receipt").toString().contains("QUEUED"));assertTrue(b.get(10,TimeUnit.SECONDS).get("receipt").toString().contains("QUEUED"));
  }
  assertEquals("UNKNOWN",actions.view(actions.action(id,false)).get("verification"));
  assertEquals(1,db.queryForObject("select count(*) from ops_audit where audit_action='AGENT_ACTION_EXECUTE'",Integer.class));
  assertEquals(1,db.queryForObject("select count(*) from outbox_events where event_id='evt'",Integer.class));
  assertEquals("PENDING",db.queryForObject("select status from outbox_events where event_id='evt'",String.class));
 }
}
