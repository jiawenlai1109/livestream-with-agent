package cn.livestream;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import tools.jackson.databind.ObjectMapper;

/** Fixed, bounded reads for delivery investigation; never exposes payloads or error text. */
public final class MqAgentTools {
  private MqAgentTools() {}
  static void common(Map<String,Object> f,int n,String cursor) {
    if (f == null || n < 1 || (cursor != null && !cursor.isEmpty())) throw new IllegalArgumentException("Invalid filters");
  }
  static String id(Object v) {
    if (!(v instanceof String s) || !s.matches("[A-Za-z0-9_-]{1,100}")) throw new IllegalArgumentException("Invalid ID");
    return s;
  }
  static List<Map<String,Object>> rows(JdbcTemplate db,String sql,Object... args) {
    return db.query(sql,(rs,n)-> { Map<String,Object> m=new LinkedHashMap<>(); var md=rs.getMetaData();
      for(int i=1;i<=md.getColumnCount();i++) { Object v=rs.getObject(i); if(v instanceof Timestamp t) v=t.toInstant().toString(); m.put(md.getColumnLabel(i).toLowerCase(Locale.ROOT),v); } return m; },args);
  }
  static final String SELECT="select o.event_id,o.event_type,o.event_version,o.aggregate_id,o.occurred_at,o.status,o.attempts,o.next_attempt_at,o.lease_until,o.sent_at,i.consumed_at,f.attempts consumer_attempts,f.updated_at consumer_updated_at,c.status compensation_status,c.attempts compensation_attempts,c.next_attempt_at compensation_next_attempt_at from outbox_events o left join outbox_inbox i on i.event_id=o.event_id left join outbox_consumer_failures f on f.event_id=o.event_id left join compensation_tasks c on c.event_id=o.event_id ";
  static Map<String,Object> bounded(List<Map<String,Object>> rows,int n) { int limit=Math.min(20,n); return Map.of("items",new ArrayList<>(rows.subList(0,Math.min(limit,rows.size()))),"complete",rows.size()<=limit); }
  @Component public static class Trace implements AgentReadTool {
    final JdbcTemplate db; public Trace(JdbcTemplate db){this.db=db;} public String toolId(){return "get_event_trace";}
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> query(Map<String,Object> f,int n,String c) { common(f,n,c);
      if (!(f.keySet().equals(Set.of("eventId")) || f.keySet().equals(Set.of("aggregateId")))) throw new IllegalArgumentException("Invalid trace filters");
      String col=f.containsKey("eventId")?"o.event_id":"o.aggregate_id"; String value=id(f.values().iterator().next());
      return bounded(rows(db,SELECT+"where "+col+"=? order by o.occurred_at,o.event_id limit 21",value),n);
    }
  }
  @Component public static class Issues implements AgentReadTool {
    final JdbcTemplate db; public Issues(JdbcTemplate db){this.db=db;} public String toolId(){return "list_reliability_issues";}
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> query(Map<String,Object> f,int n,String c) { common(f,n,c);
      if (!(f.keySet().equals(Set.of("kind")) || f.keySet().equals(Set.of("kind","from","to"))) || !Set.of("PUBLISH","CONSUMER").contains(f.get("kind"))) throw new IllegalArgumentException("Invalid issue filters");
      String condition=f.get("kind").equals("PUBLISH")?"(o.status='PENDING' or o.status='DEAD')":"(f.event_id is not null or c.status='MANUAL' or (o.status='SENT' and i.event_id is null))";
      List<Object> args=new ArrayList<>(); String window="";
      if(f.size()==3) { try { String a=(String)f.get("from"),b=(String)f.get("to"); if(!a.endsWith("Z")||!b.endsWith("Z")) throw new IllegalArgumentException(); Instant from=Instant.parse(a),to=Instant.parse(b); if(!to.isAfter(from)||Duration.between(from,to).compareTo(Duration.ofDays(31))>0) throw new IllegalArgumentException(); args.add(Timestamp.from(from));args.add(Timestamp.from(to));window=" and o.occurred_at>=? and o.occurred_at<?"; } catch(RuntimeException e){throw new IllegalArgumentException("Invalid UTC window");} }
      var found=rows(db,SELECT+"where "+condition+window+" order by o.occurred_at,o.event_id limit 21",args.toArray());
      if (f.get("kind").equals("CONSUMER")) {
        String orphanWindow=f.size()==3?" and f.updated_at>=? and f.updated_at<?":"";
        found.addAll(rows(db,"select f.event_id,f.event_type,f.attempts consumer_attempts,f.updated_at consumer_updated_at from outbox_consumer_failures f left join outbox_events o on o.event_id=f.event_id where o.event_id is null"+orphanWindow+" order by f.updated_at,f.event_id limit 21",args.toArray()));
        found.sort(Comparator.comparing((Map<String,Object> row)->Objects.toString(row.get("occurred_at"),Objects.toString(row.get("consumer_updated_at"),""))).thenComparing(row->Objects.toString(row.get("event_id"),"")));
      }
      return bounded(found,n);
    }
  }
  @Component public static class Metrics implements AgentReadTool {
    private static final List<String> QUEUES=List.of("livestream.m2","livestream.m2.failed");
    private final org.springframework.beans.factory.ObjectProvider<org.springframework.amqp.rabbit.connection.ConnectionFactory> factories;
    private final boolean enabled;
    private final List<String> queues;
    @org.springframework.beans.factory.annotation.Autowired
    public Metrics(org.springframework.beans.factory.ObjectProvider<org.springframework.amqp.rabbit.connection.ConnectionFactory> factories,
        @org.springframework.beans.factory.annotation.Value("${ls.agent.queue-telemetry.enabled:false}") boolean enabled) {
      this(factories,enabled,QUEUES);
    }
    Metrics(org.springframework.beans.factory.ObjectProvider<org.springframework.amqp.rabbit.connection.ConnectionFactory> factories,boolean enabled,List<String> queues) {
      this.factories=factories; this.enabled=enabled; this.queues=List.copyOf(queues);
    }
    public String toolId(){return "get_queue_metrics";}
    public Map<String,Object> query(Map<String,Object> f,int n,String c){
      common(f,n,c); if(!f.isEmpty()) throw new IllegalArgumentException("Invalid metrics filters");
      if(!enabled) return Map.of("items",List.of(Map.of("available",false,"reason","disabled")),"complete",true);
      List<Map<String,Object>> results=new ArrayList<>();
      for(String queue:queues) {
        org.springframework.amqp.rabbit.connection.Connection connection=null;
        com.rabbitmq.client.Channel channel=null;
        try {
          var factory=factories.getIfUnique();
          if(factory==null) throw new IllegalStateException("No unique broker connection");
          connection=factory.createConnection(); channel=connection.createChannel(false);
          var info=channel.queueDeclarePassive(queue);
          results.add(Map.of("queue",queue,"available",true,"ready_messages",info.getMessageCount(),"consumers",info.getConsumerCount()));
        } catch(Exception ex) {
          results.add(Map.of("queue",queue,"available",false));
        } finally {
          if(channel!=null) try {channel.close();} catch(Exception ignored) {}
          if(connection!=null) try {connection.close();} catch(Exception ignored) {}
        }
      }
      boolean available=results.stream().allMatch(row->Boolean.TRUE.equals(row.get("available")));
      return Map.of("items",List.of(Map.of("available",available,"queues",results)),"complete",true);
    }
  }
  @Component public static class Preview implements AgentReadTool {
    final JdbcTemplate db; final ObjectMapper json=new ObjectMapper(); public Preview(JdbcTemplate db){this.db=db;} public String toolId(){return "preview_outbox_replay";}
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> query(Map<String,Object> f,int n,String c) { common(f,n,c); if(!f.keySet().equals(Set.of("eventId"))) throw new IllegalArgumentException("Invalid preview filters"); String event=id(f.get("eventId"));
      var es=rows(db,SELECT+"where o.event_id=?",event); if(es.isEmpty()) return result(event,"NO_ORIGINAL"); var e=es.get(0);
      if(!"seckill.entitlement.requested".equals(e.get("event_type")) || ((Number)e.get("event_version")).intValue()!=1) return result(event,"INVALID_OR_UNSUPPORTED");
      String aggregate=(String)e.get("aggregate_id");
      var order=rows(db,"select id,status,campaign_id,reservation_id,user_id,entitlement_name from seckill_orders where id=?",aggregate);
      if(order.size()!=1 || !"PAID".equals(order.get(0).get("status"))) return result(event,"INVALID_BUSINESS_STATE");
      String raw;
      try { raw=db.queryForObject("select payload_json from outbox_events where event_id=?",String.class,event); var p=json.readTree(raw); var o=order.get(0);
        if(!p.isObject() || !Objects.equals(p.path("orderId").asText(),aggregate) || !Objects.equals(p.path("campaignId").asText(),o.get("campaign_id")) || !Objects.equals(p.path("reservationId").asText(),o.get("reservation_id")) || !Objects.equals(p.path("userId").asText(),o.get("user_id")) || !Objects.equals(p.path("entitlementName").asText(),o.get("entitlement_name"))) return result(event,"INVALID_OR_UNSUPPORTED");
      } catch(RuntimeException ex){return result(event,"INVALID_OR_UNSUPPORTED");}
      boolean applied=!rows(db,"select order_id from seckill_entitlements where order_id=?",aggregate).isEmpty();
      if(applied) return result(event,"ALREADY_APPLIED");
      if(e.get("consumed_at")!=null) return result(event,"CONSUMED");
      if("PENDING".equals(e.get("status"))) return result(event,"ALREADY_QUEUED");
      int failures=e.get("consumer_attempts")==null?0:((Number)e.get("consumer_attempts")).intValue();
      if(!"DEAD".equals(e.get("status")) && failures<5 && !"MANUAL".equals(e.get("compensation_status"))) return result(event,"NOT_REPLAYABLE");
      try {
        String material=json.writeValueAsString(List.of(e,order.get(0),raw,"entitlement_absent"));
        String fingerprint=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(material.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return Map.of("items",List.of(Map.of("event_id",event,"state","ELIGIBLE","event_type","seckill.entitlement.requested","preview_fingerprint",fingerprint)),"complete",true);
      } catch(java.security.NoSuchAlgorithmException ex) {throw new IllegalStateException(ex);}
    }
    Map<String,Object> result(String event,String state){return Map.of("items",List.of(Map.of("event_id",event,"state",state)),"complete",true);}
  }
}
