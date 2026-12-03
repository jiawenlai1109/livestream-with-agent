package cn.livestream;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
class SysAgentReadToolTest {
 @Test void mysqlMigratedSchemaReadOnly() {
  var url=System.getenv("P22_MYSQL_URL"); org.junit.jupiter.api.Assumptions.assumeTrue(url != null && !url.isBlank());
  var db=new JdbcTemplate(new DriverManagerDataSource(url,System.getenv("P22_MYSQL_USER"),System.getenv("P22_MYSQL_PASSWORD")));
  assertEquals("agent_sys", db.queryForObject("select database()",String.class));
  assertEquals(0,db.queryForObject("select count(*) from information_schema.tables where table_schema=database()",Integer.class),"dedicated test schema must be empty");
  org.flywaydb.core.Flyway.configure().dataSource(db.getDataSource()).locations("classpath:db/migration").load().migrate();
  var socket=new SocketHub(null,null,null,null); var outcomes=new TradeOutcomeMetrics();
  var row=(Map<?,?>)((List<?>)new SysAgentReadTool(db,socket,outcomes,new SysAgentSampler(socket,outcomes),new ChatAcceptanceMeter()).query(Map.of(),1,null).get("items")).get(0);
  assertEquals("UP",((Map<?,?>)row.get("readiness")).get("status"));
  assertTrue(((Map<?,?>)row.get("metrics")).containsKey("database_backlog"));
 }
 @Test void chatScopeUsesLocalBoundedMeter() {
  var db=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:chatp22", "sa", ""));
  var socket=new SocketHub(null,null,null,null); var outcomes=new TradeOutcomeMetrics();
  long now=(System.currentTimeMillis()/1000)*1000; var chat=new ChatAcceptanceMeter(()->now+5000);
  chat.accept("room","session",now+6000);
  var tool=new SysAgentReadTool(db,socket,outcomes,new SysAgentSampler(socket,outcomes),chat);
  var filters=Map.<String,Object>of("roomId","room","sessionId","session","from",java.time.Instant.ofEpochMilli(now+6000).toString(),"to",java.time.Instant.ofEpochMilli(now+7000).toString());
  var result=tool.query(filters,1,null); var row=(Map<?,?>)((List<?>)result.get("items")).get(0);
  var sample=(Map<?,?>)((Map<?,?>)row.get("metrics")).get("chat_acceptance");
  assertEquals(1L,sample.get("acceptedChat")); assertEquals(false,sample.get("complete")); assertEquals(false,result.get("complete"));
  assertThrows(IllegalArgumentException.class,()->tool.query(Map.of("roomId","r","sessionId","s","from","2026-01-01T00:00:00Z","to","2026-01-01T01:00:00Z"),1,null));
 }
 @Test void boundedAndOptionalHistory() {
  var db=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:p22;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
  db.execute("create table outbox_events(status varchar(20))"); db.execute("create table outbox_consumer_failures(attempts int)"); db.execute("create table compensation_tasks(status varchar(20))"); db.execute("create table reconciliation_issues(status varchar(20))");
  for(int i=0;i<1001;i++) db.update("insert into outbox_events values('PENDING')");
  var socket=new SocketHub(null,null,null,null); var outcomes=new TradeOutcomeMetrics(); var sampler=new SysAgentSampler(socket,outcomes);
  var result=new SysAgentReadTool(db,socket,outcomes,sampler,new ChatAcceptanceMeter()).query(Map.of(),1,null);
  var row=(Map<?,?>)((List<?>)result.get("items")).get(0); var backlog=(Map<?,?>)((Map<?,?>)row.get("metrics")).get("database_backlog");
  assertEquals(Map.of("count",1000,"capped",true),backlog.get("outbox_pending")); assertEquals(false,result.get("complete"));
  sampler.sample(); assertTrue(sampler.window(java.time.Instant.EPOCH,java.time.Instant.now().plusSeconds(1)).isEmpty()); sampler.enabled=true; sampler.sample(); assertEquals(1,sampler.window(java.time.Instant.EPOCH,java.time.Instant.now().plusSeconds(1)).size());
  assertThrows(IllegalArgumentException.class,()->new SysAgentReadTool(db,socket,outcomes,sampler,new ChatAcceptanceMeter()).query(Map.of("host","arbitrary"),1,null));
 }
 @Test void readinessFailureIsNotZeroBacklog() {
  var db=new JdbcTemplate(new DriverManagerDataSource("jdbc:invalid:p22", "sa", "")); var socket=new SocketHub(null,null,null,null); var outcomes=new TradeOutcomeMetrics();
  var row=(Map<?,?>)((List<?>)new SysAgentReadTool(db,socket,outcomes,new SysAgentSampler(socket,outcomes),new ChatAcceptanceMeter()).query(Map.of(),1,null).get("items")).get(0);
  assertEquals("DOWN",((Map<?,?>)row.get("readiness")).get("status")); assertFalse(((Map<?,?>)row.get("metrics")).containsKey("database_backlog"));
 }
}
