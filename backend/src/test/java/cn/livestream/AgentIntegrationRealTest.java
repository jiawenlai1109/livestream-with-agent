package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

/** Opt in only against a dedicated empty schema and disposable RabbitMQ probe objects. */
@EnabledIfEnvironmentVariable(named="AGENT_P11_JDBC_URL",matches=".+")
class AgentIntegrationRealTest {
 @Test void mysqlTransactionAndRabbitConfirmation() throws Exception {
  var source=new DriverManagerDataSource(System.getenv("AGENT_P11_JDBC_URL"),System.getenv("AGENT_P11_DB_USER"),System.getenv("AGENT_P11_DB_PASSWORD"));
  var db=new JdbcTemplate(source);
  db.execute("create table if not exists accounts (id varchar(36) primary key, role_name varchar(20) not null)");
  db.execute("create table if not exists account_blocks (user_id varchar(36) primary key)");
  boolean absent=db.queryForObject("select count(*) from information_schema.tables where table_schema=database() and table_name='agent_tasks'",Integer.class)==0;
  if(absent) new ResourceDatabasePopulator(new ClassPathResource("db/migration/V12__agent_control.sql")).execute(source);
  if(db.queryForObject("select count(*) from information_schema.tables where table_schema=database() and table_name='outbox_events'",Integer.class)==0)
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V2__outbox.sql")).execute(source);
  String suffix=UUID.randomUUID().toString(), ownerId=UUID.randomUUID().toString();
  db.update("insert into accounts(id,role_name) values (?, 'OPERATOR')",ownerId);
  var owner=new State.User(ownerId,"probe","OPERATOR");
  AgentReadTool tool=new AgentReadTool(){public String toolId(){return "get_business_metrics";} public Map<String,Object> query(Map<String,Object> f,int p,String c){return Map.of("items",List.of(),"complete",true);}};
  var svc=new AgentControlService(db,List.of(tool),"runtime-probe");
  var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
  String rollbackKey="rollback-"+suffix;
  String[] rolledBackId=new String[1];
  assertThrows(IllegalStateException.class,()->tx.execute(status->{rolledBackId[0]=(String)svc.create(owner,Map.of("clientRequestId",rollbackKey,"prompt","test","domain","BIZ")).get("taskId");throw new IllegalStateException("rollback");}));
  assertEquals(0,db.queryForObject("select count(*) from agent_tasks where owner_id=? and client_request_id=?",Integer.class,ownerId,rollbackKey));
  assertEquals(0,db.queryForObject("select count(*) from agent_control_outbox where task_id=?",Integer.class,rolledBackId[0]));
  var input=Map.<String,Object>of("clientRequestId","create-"+suffix,"prompt","test","domain","BIZ");
  var created=tx.execute(s->svc.create(owner,input)); String id=(String)created.get("taskId");
  assertEquals(id,tx.execute(s->svc.create(owner,input)).get("taskId"));
  assertThrows(ApiError.class,()->tx.execute(s->svc.create(owner,Map.of("clientRequestId","create-"+suffix,"prompt","changed","domain","BIZ"))));
  assertEquals(1,db.queryForObject("select count(*) from agent_control_outbox where task_id=?",Integer.class,id));
  var race=Map.<String,Object>of("clientRequestId","race-"+suffix,"prompt","race","domain","BIZ");
  var gate=new java.util.concurrent.CountDownLatch(1);
  try (var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
    var a=pool.submit(()->{gate.await();return tx.execute(s->svc.create(owner,race));});
    var b=pool.submit(()->{gate.await();return tx.execute(s->svc.create(owner,race));});
    gate.countDown();
    String raceId=(String)a.get(10,java.util.concurrent.TimeUnit.SECONDS).get("taskId");
    assertEquals(raceId,b.get(10,java.util.concurrent.TimeUnit.SECONDS).get("taskId"));
    assertEquals(1,db.queryForObject("select count(*) from agent_control_outbox where task_id=?",Integer.class,raceId));
  }
  String grant=(String)svc.context(svc.authorized(id)).get("grantId");
  svc.query(id,"get_business_metrics",Map.of("grantId",grant,"filters",Map.of()));
  tx.execute(s->svc.control(id,owner,"reauthorize",Map.of("expectedVersion",1)));
  assertThrows(ApiError.class,()->svc.query(id,"get_business_metrics",Map.of("grantId",grant,"filters",Map.of())));
  String current=(String)svc.context(svc.authorized(id)).get("grantId");
  svc.query(id,"get_business_metrics",Map.of("grantId",current,"filters",Map.of()));
  var mq=tx.execute(s->svc.create(owner,Map.of("clientRequestId","sampler-"+suffix,"prompt","check dead outbox","domain","MQ")));
  String mqId=(String)mq.get("taskId"), sourceId="probe-"+suffix;
  db.update("insert into outbox_events(event_id,event_type,event_version,aggregate_id,occurred_at,payload_json,status,attempts,next_attempt_at) values (?,'probe',1,?,?,'{}','DEAD',5,?)",sourceId,sourceId,java.sql.Timestamp.from(Instant.now()),java.sql.Timestamp.from(Instant.now()));
  var sampler=new AgentAnomalySampler(db,svc);
  tx.execute(s->sampler.sample(mqId,20));
  assertEquals(1,db.queryForObject("select count(*) from agent_signal_cases where task_id=? and source_event_id=?",Integer.class,mqId,sourceId));
  tx.execute(s->sampler.sample(mqId,20));
  assertEquals(1,db.queryForObject("select count(*) from agent_signal_cases where task_id=? and source_event_id=?",Integer.class,mqId,sourceId));
  var connection=new CachingConnectionFactory(System.getenv("AGENT_P11_RABBIT_HOST"),Integer.parseInt(System.getenv("AGENT_P11_RABBIT_PORT")));
  connection.setUsername(System.getenv("AGENT_P11_RABBIT_USER")); connection.setPassword(System.getenv("AGENT_P11_RABBIT_PASSWORD"));
  RabbitTemplate rabbit=AgentMessagingConfiguration.agentRabbitTemplate(connection); RabbitAdmin admin=new RabbitAdmin(rabbit);
  String exchange="agent.p11.probe."+suffix, queue="agent.p11.probe."+suffix;
  var ex=new TopicExchange(exchange,false,true); var q=new org.springframework.amqp.core.Queue(queue,false,true,false);
  try {
   admin.declareExchange(ex);admin.declareQueue(q);admin.declareBinding(BindingBuilder.bind(q).to(ex).with("agent.task.requested"));
   var relay=new AgentOutboxRelay(db,rabbit,exchange);
   String event=db.queryForObject("select event_id from agent_control_outbox where task_id=? and event_type='agent.task.requested'",String.class,id);
   relay.publish(event); assertEquals("SENT",db.queryForObject("select status from agent_control_outbox where event_id=?",String.class,event));
   assertNotNull(rabbit.receive(queue,2000));
   relay.publish(event); assertNull(rabbit.receive(queue,300));
   String unroutable=db.queryForObject("select event_id from agent_control_outbox where task_id=? and event_type='agent.task.authorization_changed'",String.class,id);
   relay.publish(unroutable);
   assertEquals("PENDING",db.queryForObject("select status from agent_control_outbox where event_id=?",String.class,unroutable));
   assertEquals(1,db.queryForObject("select attempts from agent_control_outbox where event_id=?",Integer.class,unroutable));
  } finally { admin.deleteQueue(queue); admin.deleteExchange(exchange); connection.destroy(); }
 }
}


