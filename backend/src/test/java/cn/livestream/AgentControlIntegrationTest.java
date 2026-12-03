package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class AgentControlIntegrationTest {
 JdbcTemplate db; AgentControlService service; State.User operator=new State.User("owner","operator","OPERATOR");
 @BeforeEach void setup(){
   var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
   db=new JdbcTemplate(ds);
   db.execute("create table accounts(id varchar(36) primary key, role_name varchar(20))");
   db.execute("create table account_blocks(user_id varchar(36))");
   db.update("insert into accounts values ('owner','OPERATOR')");
   new ResourceDatabasePopulator(new ClassPathResource("db/migration/V12__agent_control.sql")).execute(ds);
   AgentReadTool tool=new AgentReadTool(){public String toolId(){return "get_business_metrics";} public Map<String,Object> query(Map<String,Object> f,int n,String c){if (f.containsKey("bad")) throw new IllegalArgumentException("sensitive details"); return Map.of("items",List.of(),"complete",true);}};
   service=new AgentControlService(db,List.of(tool),"runtime-secret");
 }
 @Test void ownerIdempotencyCurrentGrantAndDomainAreEnforced(){
   var body=Map.<String,Object>of("clientRequestId","one","prompt","question","domain","BIZ");
   var created=service.create(operator,body); String id=(String)created.get("taskId"), grant=(String)service.context(service.authorized((String)created.get("taskId"))).get("grantId");
   assertEquals(id,service.create(operator,body).get("taskId"));
   assertThrows(ApiError.class,()->service.create(operator,Map.of("clientRequestId","one","prompt","other","domain","BIZ")));
   assertThrows(ApiError.class,()->service.owned(id,new State.User("other","other","OPERATOR"),false));
   assertThrows(ApiError.class,()->service.runtime("Bearer wrong")); service.runtime("Bearer runtime-secret");
   assertEquals(true,((Map<?,?>)service.query(id,"get_business_metrics",Map.of("grantId",grant,"filters",Map.of()))).get("complete"));
   assertThrows(ApiError.class,()->service.query(id,"get_business_metrics",Map.of("grantId",grant,"filters",Map.of("bad",true))));
   assertThrows(ApiError.class,()->service.query(id,"get_order_diagnostics",Map.of("grantId",grant,"filters",Map.of())));
   var updated=service.control(id,operator,"reauthorize",Map.of("expectedVersion",1));
   assertNotEquals(grant,service.context(service.authorized(id)).get("grantId"));
   assertThrows(ApiError.class,()->service.query(id,"get_business_metrics",Map.of("grantId",grant,"filters",Map.of())));
   assertThrows(ApiError.class,()->service.control(id,operator,"cancel",Map.of("expectedVersion",1)));
   service.control(id,operator,"cancel",Map.of("expectedVersion",2));
   assertThrows(ApiError.class,()->service.authorized(id));
   assertEquals("CANCELLED", service.context(service.authorized(id,true)).get("status"));
   assertFalse(created.containsKey("grantId"));
   assertEquals(3,db.queryForObject("select count(*) from agent_control_outbox",Integer.class));
 }
 @Test void revokedOwnerAndExpiredGrantAreRejected(){
   var c=service.create(operator,Map.of("clientRequestId","two","prompt","q","domain","BIZ")); String id=(String)c.get("taskId");
   db.update("update accounts set role_name='VIEWER' where id='owner'"); assertThrows(ApiError.class,()->service.authorized(id));
   db.update("update accounts set role_name='OPERATOR' where id='owner'");
   db.update("update agent_tasks set grant_expires_at=? where id=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(1)),id);
   assertThrows(ApiError.class,()->service.authorized(id));
 }
 @Test void samplesOnlyBoundedNewDeadEventsForAuthorizedMqTask(){
   db.execute("create table outbox_events(event_id varchar(100) primary key,status varchar(20),occurred_at timestamp)");
   var created=service.create(operator,Map.of("clientRequestId","sampling","prompt","check","domain","MQ"));
   String id=(String)created.get("taskId");
   for(int i=0;i<25;i++) db.update("insert into outbox_events values (?, 'DEAD', ?)","dead-"+i,java.sql.Timestamp.from(java.time.Instant.now()));
   db.update("insert into outbox_events values ('pending', 'PENDING', ?)",java.sql.Timestamp.from(java.time.Instant.now()));
   var sampler=new AgentAnomalySampler(db,service);
   assertEquals(20,sampler.sample(id,100)); assertEquals(5,sampler.sample(id,100)); assertEquals(0,sampler.sample(id,100));
   assertEquals(25,db.queryForObject("select count(*) from agent_control_outbox where event_type='agent.signal.queue_anomaly'",Integer.class));
   db.update("update accounts set role_name='VIEWER' where id='owner'");
   assertThrows(ApiError.class,()->sampler.sample(id,10));
 }
}
