package cn.livestream;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
@ConditionalOnProperty(name="ls.agent.enabled", havingValue="true")
class AgentControlService {
  final JdbcTemplate db;
  final ObjectMapper json = new ObjectMapper();
  final Map<String, AgentReadTool> tools = new HashMap<>();
  final String runtimeToken;
  AgentControlService(JdbcTemplate db, List<AgentReadTool> tools, @Value("${ls.agent.runtime-token:}") String runtimeToken) {
    this.db=db; this.runtimeToken=runtimeToken;
    for (var tool:tools) if (this.tools.putIfAbsent(tool.toolId(),tool)!=null) throw new IllegalStateException("Duplicate agent tool");
  }
  void runtime(String token) {
    if (runtimeToken.isBlank() || token == null || !MessageDigest.isEqual(("Bearer "+runtimeToken).getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) throw new ApiError(401,"UNAUTHENTICATED");
  }
  static String required(Object o, int max) {
    if (!(o instanceof String s) || s.isBlank() || s.length()>max) throw new ApiError(400,"INVALID_REQUEST");
    return s;
  }
  static void keys(Map<String,Object> m, String... keys) { if (!Set.of(keys).containsAll(m.keySet())) throw new ApiError(400,"INVALID_REQUEST"); }
  private static final Set<String> DOMAINS=Set.of("BIZ","ORDER","SYS","MQ");
  @SuppressWarnings("unchecked")
  Map<String,Object> parseFilters(Object value){
    try { return json.readValue((String)value,Map.class); } catch(Exception e){throw new IllegalStateException("Invalid stored task filters");}
  }
  String encodeFilters(Object value){
    if (!(value instanceof Map<?,?>)) throw new ApiError(400,"INVALID_REQUEST");
    try {String raw=json.writeValueAsString(value); if(raw.length()>4000)throw new ApiError(400,"INVALID_REQUEST");return raw;}
    catch(ApiError e){throw e;} catch(Exception e){throw new ApiError(400,"INVALID_REQUEST");}
  }
  String effectiveDomain(Map<String,Object> r){return (String)(r.get("effective_domain")==null?r.get("domain"):r.get("effective_domain"));}
  Map<String,Object> effectiveFilters(Map<String,Object> r){return parseFilters(r.get("effective_filters")==null?r.get("filters"):r.get("effective_filters"));}
  /** Only explicit plans or unambiguous structured single-domain inputs grant tools. */
  Set<String> domains(String domain,Map<String,Object> filters){
    if (DOMAINS.contains(domain)) {
      if(filters.containsKey("domains"))throw new ApiError(400,"INVALID_REQUEST");
      return Set.of(domain);
    }
    if (!"AUTO".equals(domain))throw new ApiError(400,"INVALID_REQUEST");
    if (filters.containsKey("domains")) {
      if (!filters.keySet().equals(Set.of("domains")) || !(filters.get("domains") instanceof List<?> list) || list.size()<2 || list.size()>3)throw new ApiError(400,"INVALID_REQUEST");
      Set<String> scope=new LinkedHashSet<>();
      for(Object element:list){
        if(!(element instanceof Map<?,?> entry) || !entry.keySet().equals(Set.of("domain","filters")) || !(entry.get("domain") instanceof String d) || !DOMAINS.contains(d) || !(entry.get("filters") instanceof Map<?,?> child) || child.containsKey("domains") || !scope.add(d))throw new ApiError(400,"INVALID_REQUEST");
      }
      return scope;
    }
    Set<String> keys=filters.keySet();
    if(keys.equals(Set.of("from","to")))return Set.of("BIZ");
    Object kind=filters.get("kind");
    if(kind instanceof String k && Set.of("gift","recharge","seckill").contains(k) && (keys.equals(Set.of("kind","orderId")) || keys.equals(Set.of("kind","orderIds")) || keys.equals(Set.of("kind","from","to")))) return Set.of("ORDER");
    if(keys.equals(Set.of("eventId")) || keys.equals(Set.of("aggregateId")) || (kind instanceof String k && Set.of("PUBLISH","CONSUMER").contains(k) && (keys.equals(Set.of("kind")) || keys.equals(Set.of("kind","from","to"))))) return Set.of("MQ");
    return Set.of(); // ambiguous: WAITING_INPUT, no tool grant
  }
  String toolDomain(String tool){return switch(tool){case "get_business_metrics"->"BIZ"; case "get_order_diagnostics"->"ORDER"; case "get_system_snapshot"->"SYS"; case "list_reliability_issues","get_event_trace","get_queue_metrics","preview_outbox_replay"->"MQ"; default->null;};}
  @Transactional
  Map<String,Object> create(State.User owner, Map<String,Object> body) {
    keys(body,"clientRequestId","prompt","domain","filters");
    String filters=encodeFilters(body.getOrDefault("filters",Map.of()));
    String key=required(body.get("clientRequestId"),128), prompt=required(body.get("prompt"),4000), domain=required(body.get("domain"),16);
    domains(domain,parseFilters(filters));
    var existing=db.queryForList("select * from agent_tasks where owner_id=? and client_request_id=?",owner.userId(),key);
    if (!existing.isEmpty()) return same(existing.get(0),prompt,domain,filters);
    String id=UUID.randomUUID().toString(), grant=UUID.randomUUID().toString(); Instant now=Instant.now();
    try { db.update("insert into agent_tasks(id,owner_id,client_request_id,prompt,filters,domain,status,version,grant_id,grant_expires_at,created_at,updated_at) values (?,?,?,?,?,?,'QUEUED',1,?,?,?,?)",id,owner.userId(),key,prompt,filters,domain,grant,Timestamp.from(now.plusSeconds(7200)),Timestamp.from(now),Timestamp.from(now)); }
    catch (DuplicateKeyException e) { var duplicate=db.queryForList("select * from agent_tasks where owner_id=? and client_request_id=? for update",owner.userId(),key); if (duplicate.isEmpty()) throw new ApiError(409,"CONFLICT"); return same(duplicate.get(0),prompt,domain,filters); }
    event(id,grant,"agent.task.requested",now);
    return view(db.queryForMap("select * from agent_tasks where id=?",id));
  }
  Map<String,Object> same(Map<String,Object> row,String prompt,String domain,String filters) {
    if (!prompt.equals(row.get("prompt")) || !domain.equals(row.get("domain")) || !parseFilters(filters).equals(parseFilters(row.get("filters")))) throw new ApiError(409,"CONFLICT"); return view(row);
  }
  Map<String,Object> row(String id, boolean lock) {
    var rows=db.queryForList("select * from agent_tasks where id=?"+(lock?" for update":""), id);
    if (rows.isEmpty()) throw new ApiError(404,"NOT_FOUND"); return rows.get(0);
  }
  Map<String,Object> owned(String id, State.User user, boolean lock) {
    var r=row(id,lock); if (!user.userId().equals(r.get("owner_id"))) throw new ApiError(404,"NOT_FOUND"); return r;
  }
  List<Map<String,Object>> listOwned(State.User owner) {
    return db.queryForList("select * from agent_tasks where owner_id=? order by created_at desc limit 100",owner.userId()).stream().map(this::view).toList();
  }
  Map<String,Object> view(Map<String,Object> r) {
    return Map.of("taskId",r.get("id"),"domain",effectiveDomain(r),"prompt",r.get("prompt"),"status",r.get("status"),"version",r.get("version"),"filters",effectiveFilters(r));
  }
  @Transactional
  Map<String,Object> control(String id, State.User user, String action, Map<String,Object> body) {
    if (action.equals("claim")) throw new ApiError(409,"CLAIM_UNAVAILABLE");
    keys(body,"expectedVersion","content","domain","filters"); Object v=body.get("expectedVersion");
    if (!(v instanceof Integer || v instanceof Long) || ((Number)v).longValue()<1) throw new ApiError(400,"INVALID_REQUEST");
    var r=owned(id,user,true); if (((Number)r.get("version")).longValue()!=((Number)v).longValue()) throw new ApiError(409,"CONFLICT");
    String status=(String)r.get("status"); if (Set.of("SUCCEEDED","PARTIAL","NEEDS_MANUAL","FAILED","CANCELLED").contains(status)) throw new ApiError(409,"CONFLICT");
    String content=null; if (body.containsKey("content")) content=required(body.get("content"),4000);
    boolean structured=body.containsKey("domain")||body.containsKey("filters");
    if (action.equals("input") && content==null && !structured) throw new ApiError(400,"INVALID_REQUEST");
    if (!action.equals("input") && (content!=null || structured)) throw new ApiError(400,"INVALID_REQUEST");
    if (structured) {
      String oldDomain=effectiveDomain(r), nextDomain=body.containsKey("domain")?required(body.get("domain"),16):oldDomain;
      Map<String,Object> oldFilters=effectiveFilters(r);
      String nextFilters=encodeFilters(body.getOrDefault("filters",oldFilters));
      Map<String,Object> next=parseFilters(nextFilters);
      if ((!oldDomain.equals(nextDomain) || !oldFilters.equals(next))
          && AgentConversationService.linkedOrder(db,id)!=null) throw new ApiError(409,"CONVERSATION_SCOPE_LOCKED");
      if(!oldDomain.equals(nextDomain) && !"AUTO".equals(oldDomain))throw new ApiError(403,"FORBIDDEN");
      domains(nextDomain,next);
      db.update("update agent_tasks set effective_domain=?,effective_filters=? where id=?",nextDomain,nextFilters,id);
    }
    Instant now=Instant.now(); String grant=(String)r.get("grant_id");
    boolean renew=action.equals("reauthorize")||action.equals("input");
    if (renew) grant=UUID.randomUUID().toString();
    String newStatus=action.equals("cancel")?"CANCELLED":status;
    db.update("update agent_tasks set status=?,version=version+1,grant_id=?,grant_expires_at=?,updated_at=? where id=?",newStatus,grant,renew?Timestamp.from(now.plusSeconds(7200)):r.get("grant_expires_at"),Timestamp.from(now),id);
    String type=switch(action) {case "cancel"->"agent.task.cancelled"; case "reauthorize"->"agent.task.authorization_changed"; case "input"->"agent.task.input"; case "claim"->"agent.task.authorization_changed"; default->throw new ApiError(404,"NOT_FOUND");};
    // Content stays in the authority store, never in the notification.
    if (content!=null) db.update("insert into agent_task_inputs(id,task_id,content,created_at) values (?,?,?,?)",UUID.randomUUID().toString(),id,content,Timestamp.from(now));
    event(id,grant,type,now); return view(row(id,false));
  }
  void event(String id,String grant,String type,Instant now) {
    try { db.update("insert into agent_control_outbox(event_id,task_id,event_type,payload,occurred_at,status,next_attempt_at) values (?,?,?,?,?,'PENDING',?)",UUID.randomUUID().toString(),id,type,json.writeValueAsString(Map.of("taskId",id,"grantId",grant)),Timestamp.from(now),Timestamp.from(now)); }
    catch (Exception e) { throw new IllegalStateException(e); }
  }
  Map<String,Object> authorized(String id) { return authorized(id, false); }
  Map<String,Object> authorized(String id, boolean forContext) {
    var r=row(id,false); String owner=(String)r.get("owner_id");
    var accounts=db.queryForList("select role_name from accounts where id=? and not exists(select 1 from account_blocks where user_id=?)",owner,owner);
    if (accounts.isEmpty() || !Set.of("ADMIN","OPERATOR").contains(accounts.get(0).get("role_name")) || (!forContext && ((Timestamp)r.get("grant_expires_at")).toInstant().isBefore(Instant.now())) || (!forContext && Set.of("SUCCEEDED","PARTIAL","NEEDS_MANUAL","FAILED","CANCELLED").contains(r.get("status")))) throw new ApiError(403,"FORBIDDEN");
    return r;
  }
  Map<String,Object> context(Map<String,Object> r) {
    Set<String> scope=domains(effectiveDomain(r),effectiveFilters(r));
    List<String> allowed=tools.keySet().stream().filter(t -> toolDomain(t)!=null && scope.contains(toolDomain(t))).sorted().toList();
    Map<String,Object> result=new LinkedHashMap<>(view(r));
    result.put("expiresAt",((Timestamp)r.get("grant_expires_at")).toInstant().toString());
    result.put("grantId",r.get("grant_id"));
    result.put("allowedTools",allowed); result.put("ownerRef",r.get("owner_id"));
    result.put("inputs",db.queryForList("select content from agent_task_inputs where task_id=? order by created_at desc,id desc limit 100",r.get("id")));
    return result;
  }
  Object query(String id,String toolId,Map<String,Object> body) {
    keys(body,"grantId","filters","pageSize","cursor"); var r=authorized(id);
    if (!Objects.equals(r.get("grant_id"),required(body.get("grantId"),36))) throw new ApiError(403,"FORBIDDEN");
    String needed=toolDomain(toolId); if(needed==null)throw new ApiError(404,"NOT_FOUND");
    if (!domains(effectiveDomain(r),effectiveFilters(r)).contains(needed)) throw new ApiError(403,"FORBIDDEN");
    var tool=tools.get(toolId); if (tool==null) throw new ApiError(503,"TOOL_UNAVAILABLE");
    if (!(body.get("filters") instanceof Map<?,?> raw) || raw.keySet().stream().anyMatch(k->!(k instanceof String))) throw new ApiError(400,"INVALID_REQUEST");
    Object size=body.getOrDefault("pageSize",50); if (!(size instanceof Integer n) || n<1 || n>100) throw new ApiError(400,"INVALID_REQUEST");
    Object c=body.get("cursor"); if (c!=null && (!(c instanceof String) || ((String)c).length()>512)) throw new ApiError(400,"INVALID_REQUEST");
    @SuppressWarnings("unchecked") Map<String,Object> filters=(Map<String,Object>)raw;
    if ("ORDER".equals(needed)) {
      var scope=AgentConversationService.linkedOrder(db,id);
      if (scope!=null && !scope.equals(AgentConversationService.exactOrder(filters))) throw new ApiError(403,"FORBIDDEN");
    }
    try { return tool.query(filters,(Integer)size,(String)c); } catch (IllegalArgumentException e) { throw new ApiError(400,"INVALID_REQUEST"); }
  }
}
