package cn.livestream;

import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.junit.jupiter.api.Assertions.*;

class AgentP30ControlTest {
  AgentControlService service;
  AgentConversationService conversations;
  State.User operator=new State.User("owner","operator","OPERATOR");
  @BeforeEach void setup(){
    var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
    var db=new JdbcTemplate(ds);
    db.execute("create table accounts(id varchar(36) primary key,role_name varchar(20))");
    db.execute("create table account_blocks(user_id varchar(36))");
    db.update("insert into accounts values('owner','OPERATOR')");
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V12__agent_control.sql"),new ClassPathResource("db/migration/V13__agent_structured_input.sql"),
        new ClassPathResource("db/migration/V15__agent_order_conversations.sql")).execute(ds);
    List<AgentReadTool> tools=new ArrayList<>();
    for(String toolId:List.of("get_business_metrics","get_order_diagnostics","get_system_snapshot","get_event_trace","preview_outbox_replay"))tools.add(new AgentReadTool(){public String toolId(){return toolId;}public Map<String,Object> query(Map<String,Object> f,int pageSize,String cursor){return Map.of("items",List.of(),"complete",true);}});
    service=new AgentControlService(db,tools,"test");
    conversations=new AgentConversationService(db,service);
  }
  @Test void explicitCrossPlanGrantsExactlyItsDomains(){
    var order=Map.of("domain","ORDER","filters",Map.of("kind","gift","orderId","sample"));
    var sys=Map.of("domain","SYS","filters",Map.of());
    var body=Map.<String,Object>of("clientRequestId","cross","domain","AUTO","prompt","sample","filters",Map.of("domains",List.of(order,sys)));
    String id=(String)service.create(operator,body).get("taskId");
    var context=service.context(service.authorized(id));
    assertEquals(List.of("get_order_diagnostics","get_system_snapshot"),context.get("allowedTools"));
    var req=Map.<String,Object>of("grantId",context.get("grantId"),"filters",Map.of());
    assertThrows(ApiError.class,()->service.query(id,"get_event_trace",req));
    assertThrows(ApiError.class,()->service.create(operator,Map.of("clientRequestId","bad","domain","AUTO","prompt","bad","filters",Map.of("domains",List.of(order,order)))));
  }
  @Test void structuredInputRotatesGrantAndPreservesCreationIdempotency(){
    var body=Map.<String,Object>of("clientRequestId","input","domain","AUTO","prompt","ambiguous");
    String id=(String)service.create(operator,body).get("taskId");
    var old=service.context(service.authorized(id));
    assertEquals(List.of(),old.get("allowedTools"));
    var amended=service.control(id,operator,"input",Map.of("expectedVersion",1,"domain","MQ","filters",Map.of("eventId","evt")));
    assertEquals("MQ",amended.get("domain"));
    var now=service.context(service.authorized(id));
    assertNotEquals(old.get("grantId"),now.get("grantId"));
    assertEquals(Map.of("eventId","evt"),now.get("filters"));
    assertThrows(ApiError.class,()->service.query(id,"get_event_trace",Map.of("grantId",old.get("grantId"),"filters",Map.of())));
    assertEquals(id,service.create(operator,body).get("taskId"));
    assertThrows(ApiError.class,()->service.control(id,operator,"input",Map.of("expectedVersion",1,"content","stale")));
    assertThrows(ApiError.class,()->service.control(id,operator,"input",Map.of("expectedVersion",2,"domain","BIZ","filters",Map.of())));
  }
  @Test void conversationHistoryPagesStayOrderedAndExclusive() {
    String task = (String) service.create(operator, Map.of(
        "clientRequestId", "history", "prompt", "original", "domain", "ORDER",
        "filters", Map.of("kind", "seckill", "orderId", "example-order"))).get("taskId");
    var conversation = conversations.start(operator, task);
    for (int i = 1; i <= 22; i++) {
      conversations.append(operator, conversation.conversationId(), "key-" + i, "question " + i);
    }
    var latest = conversations.read(operator, conversation.conversationId(), null);
    assertEquals(20, latest.turns().size());
    assertEquals(4L, latest.olderBefore());
    assertEquals(4L, latest.turns().getFirst().turnNumber());
    assertEquals(23L, latest.turns().getLast().turnNumber());
    var earlier = conversations.read(operator, conversation.conversationId(), latest.olderBefore());
    assertEquals(List.of(1L, 2L, 3L), earlier.turns().stream()
        .map(AgentConversationService.Turn::turnNumber).toList());
    assertEquals(task, earlier.turns().getFirst().taskId());
    assertNull(earlier.olderBefore());
  }
}
