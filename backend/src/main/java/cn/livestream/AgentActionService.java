package cn.livestream;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/** Human decisions and business guard live in Java, never in model state. */
@Service
@ConditionalOnProperty(name={"ls.agent.enabled","ls.agent.actions.enabled"},havingValue="true")
class AgentActionService {
  final JdbcTemplate db; final State state; final AgentControlService control;
  final MqAgentTools.Preview preview; final DeliveryRecovery recovery; final OperationsAudit audit;
  final String executorToken; final String runtimeToken;
  AgentActionService(JdbcTemplate db, State state, AgentControlService control, MqAgentTools.Preview preview,
      DeliveryRecovery recovery, OperationsAudit audit, @Value("${ls.agent.executor-token:}") String executorToken, @Value("${ls.agent.runtime-token:}") String runtimeToken) {
    this.db=db;this.state=state;this.control=control;this.preview=preview;this.recovery=recovery;this.audit=audit;this.executorToken=executorToken;this.runtimeToken=runtimeToken;
  }
  void executor(String token) {
    if(executorToken.isBlank() || executorToken.equals(runtimeToken) || token==null ||
       !MessageDigest.isEqual(("Bearer "+executorToken).getBytes(StandardCharsets.UTF_8),token.getBytes(StandardCharsets.UTF_8))) throw new ApiError(401,"UNAUTHENTICATED");
  }
  Map<String,Object> action(String id,boolean lock) {
    return db.queryForList("select * from agent_actions where id=?"+(lock?" for update":""),id).stream().findFirst().orElseThrow(()->new ApiError(404,"NOT_FOUND"));
  }
  State.User current(String id, Set<String> roles) {
    State.User user=state.lockAccount(id);
    if(!roles.contains(user.role()) || state.blocked(id))throw new ApiError(403,"FORBIDDEN");
    return user;
  }
  void checkTask(Map<String,Object> task,String applicant,String grant,String event) {
    if(!Objects.equals(task.get("owner_id"),applicant) || !Objects.equals(task.get("grant_id"),grant) ||
       !((Timestamp)task.get("grant_expires_at")).toInstant().isAfter(Instant.now()) ||
       Set.of("CANCELLED","FAILED").contains(task.get("status")) ||
       !control.domains(control.effectiveDomain(task),control.effectiveFilters(task)).contains("MQ")) throw new ApiError(403,"FORBIDDEN");
    Map<String,Object> filters=control.effectiveFilters(task);
    boolean exact=filters.keySet().equals(Set.of("eventId")) && Objects.equals(filters.get("eventId"),event);
    if(filters.get("domains") instanceof List<?> branches) exact=branches.stream().anyMatch(b -> b instanceof Map<?,?> m && "MQ".equals(m.get("domain")) && m.get("filters") instanceof Map<?,?> f && f.keySet().equals(Set.of("eventId")) && Objects.equals(f.get("eventId"),event));
    if(!exact)throw new ApiError(403,"FORBIDDEN");
  }
  @SuppressWarnings("unchecked")
  Map<String,Object> eligible(String event,String fingerprint) {
    var result=preview.query(Map.of("eventId",event),1,null);
    var item=((List<Map<String,Object>>)result.get("items")).get(0);
    if(!"ELIGIBLE".equals(item.get("state")) || !Objects.equals(fingerprint,item.get("preview_fingerprint"))) throw new ApiError(409,"PREVIEW_CHANGED");
    return item;
  }
  String proposalKey(String task,String grant,String event,String fingerprint) {
    try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((task+"\n"+grant+"\n"+event+"\n"+fingerprint).getBytes(StandardCharsets.UTF_8)));}
    catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
  }
  Map<String,Object> lockedAction(String id) {
    var first=action(id,false);control.row((String)first.get("task_id"),true);return action(id,true);
  }
  long expected(Map<String,Object> body) {
    Object n=body.get("expectedVersion");if(!(n instanceof Integer || n instanceof Long) || ((Number)n).longValue()<1)throw new ApiError(400,"INVALID_REQUEST");return ((Number)n).longValue();
  }
  boolean version(Map<String,Object> a,long expected){return ((Number)a.get("version")).longValue()==expected;}
  Map<String,Object> terminal(Map<String,Object> a,String status) {
    db.update("update agent_actions set status=?,version=version+1 where id=?",status,a.get("id"));
    audit.add(new State.User((String)a.get("applicant_id"),"", "OPERATOR"),"AGENT_ACTION_TERMINAL",(String)a.get("id"),"guard or expiry",status);
    return view(action((String)a.get("id"),false));
  }
  @Transactional(isolation=Isolation.READ_COMMITTED)
  Map<String,Object> register(String taskId,String grant,String key,String event,String fingerprint,String evidence) {
    if(!fingerprint.matches("[0-9a-f]{64}") || !key.equals(proposalKey(taskId,grant,event,fingerprint)) || evidence.length()>4000)throw new ApiError(400,"INVALID_REQUEST");
    var task=control.row(taskId,true);String applicant=(String)task.get("owner_id");current(applicant,Set.of("ADMIN","OPERATOR"));
    var old=db.queryForList("select * from agent_actions where task_id=? and proposal_key=?",taskId,key);
    if(!old.isEmpty()) {
      var previous=old.get(0);
      if(!Objects.equals(previous.get("grant_id"),grant) || !Objects.equals(previous.get("event_id"),event) || !Objects.equals(previous.get("fingerprint"),fingerprint) || !Objects.equals(previous.get("evidence_refs"),evidence))throw new ApiError(409,"CONFLICT");
      if(Set.of("DRAFT","PENDING_REVIEW","APPROVED").contains(previous.get("status")) && !((Timestamp)previous.get("expires_at")).toInstant().isAfter(Instant.now()))return terminal(previous,"EXPIRED");
      return view(previous);
    }
    checkTask(task,applicant,grant,event);eligible(event,fingerprint);
    for(var stale:db.queryForList("select * from agent_actions where task_id=? and status in ('DRAFT','PENDING_REVIEW','APPROVED') for update",taskId)) {
      if(!((Timestamp)stale.get("expires_at")).toInstant().isAfter(Instant.now()))terminal(stale,"EXPIRED");
      else if(!Objects.equals(stale.get("grant_id"),grant))terminal(stale,"INVALIDATED");
    }
    var active=db.queryForList("select * from agent_actions where task_id=? and (status in ('DRAFT','PENDING_REVIEW','APPROVED') or (status='ACCEPTED' and receipt='QUEUED'))",taskId);
    if(active.stream().anyMatch(a -> !"ACCEPTED".equals(a.get("status")) || !"VERIFIED".equals(view(a).get("verification"))))throw new ApiError(409,"ACTION_ALREADY_ACTIVE");
    String id=UUID.randomUUID().toString();Instant now=Instant.now();
    db.update("insert into agent_actions(id,task_id,applicant_id,grant_id,event_id,fingerprint,proposal_key,evidence_refs,reason,status,version,created_at,expires_at) values (?,?,?,?,?,?,?,?,?,'DRAFT',1,?,?)",id,taskId,applicant,grant,event,fingerprint,key,evidence,"",Timestamp.from(now),Timestamp.from(now.plusSeconds(1800)));
    audit.add(current(applicant,Set.of("ADMIN","OPERATOR")),"AGENT_ACTION_DRAFT",id,"fixed replay proposal","DRAFT");return view(action(id,false));
  }
  @Transactional(isolation=Isolation.READ_COMMITTED)
  Map<String,Object> apply(State.User actor,Map<String,Object> body) {
    AgentControlService.keys(body,"taskId","eventId","previewFingerprint");
    String taskId=AgentControlService.required(body.get("taskId"),36), event=MqAgentTools.id(body.get("eventId"));
    String fp=AgentControlService.required(body.get("previewFingerprint"),64);
    var task=control.owned(taskId,actor,true);String grant=(String)task.get("grant_id");
    return register(taskId,grant,proposalKey(taskId,grant,event,fp),event,fp,"[]");
  }
  @Transactional(isolation=Isolation.READ_COMMITTED)
  Map<String,Object> submit(String id,State.User actor,Map<String,Object> body) {
    AgentControlService.keys(body,"expectedVersion","content");long v=expected(body);
    String reason=AgentControlService.required(body.get("content"),150);var a=lockedAction(id);
    if(!Objects.equals(actor.userId(),a.get("applicant_id")))throw new ApiError(404,"NOT_FOUND");
    current(actor.userId(),Set.of("ADMIN","OPERATOR"));
    if(!"DRAFT".equals(a.get("status"))) {
      if(((Number)a.get("version")).longValue()>v && Objects.equals(a.get("reason"),reason))return view(a);
      throw new ApiError(409,"CONFLICT");
    }
    if(!version(a,v))throw new ApiError(409,"CONFLICT");
    if(!((Timestamp)a.get("expires_at")).toInstant().isAfter(Instant.now()))return terminal(a,"EXPIRED");
    try {checkTask(control.row((String)a.get("task_id"),false),actor.userId(),(String)a.get("grant_id"),(String)a.get("event_id"));eligible((String)a.get("event_id"),(String)a.get("fingerprint"));}
    catch(ApiError ex){return terminal(a,"INVALIDATED");}
    db.update("update agent_actions set status='PENDING_REVIEW',version=version+1,reason=? where id=?",reason,id);
    audit.add(actor,"AGENT_ACTION_SUBMIT",id,reason,"PENDING_REVIEW");return view(action(id,false));
  }
  @Transactional(isolation=Isolation.READ_COMMITTED)
  Map<String,Object> revoke(String id,State.User actor) {
    var a=lockedAction(id); if(!Objects.equals(actor.userId(),a.get("applicant_id")))throw new ApiError(404,"NOT_FOUND");
    current(actor.userId(),Set.of("ADMIN","OPERATOR"));
    if("CANCELLED".equals(a.get("status")))return view(a);
    if(!Set.of("DRAFT","PENDING_REVIEW","APPROVED").contains(a.get("status")))throw new ApiError(409,"CONFLICT");
    var result=terminal(a,"CANCELLED");audit.add(actor,"AGENT_ACTION_REVOKE",id,"human cancelled","CANCELLED");return result;
  }
  @Transactional(isolation=Isolation.READ_COMMITTED)
  Map<String,Object> decide(String id,State.User actor,Map<String,Object> body) {
    AgentControlService.keys(body,"expectedVersion","decision","reason");long v=expected(body);
    String decision=AgentControlService.required(body.get("decision"),16), reason=AgentControlService.required(body.get("reason"),150);
    if(!Set.of("APPROVE","REJECT").contains(decision))throw new ApiError(400,"INVALID_REQUEST");
    var a=lockedAction(id);var approver=current(actor.userId(),Set.of("ADMIN"));
    if(Objects.equals(a.get("applicant_id"),actor.userId()))throw new ApiError(403,"FORBIDDEN");
    if(a.get("decision")!=null) {
      if(Objects.equals(a.get("approver_id"),actor.userId()) && Objects.equals(a.get("decision"),decision) && Objects.equals(a.get("decision_reason"),reason) && ((Number)a.get("version")).longValue()>v)return view(a);
      throw new ApiError(409,"CONFLICT");
    }
    if(!"PENDING_REVIEW".equals(a.get("status")) || !version(a,v))throw new ApiError(409,"CONFLICT");
    if(!((Timestamp)a.get("expires_at")).toInstant().isAfter(Instant.now()))return terminal(a,"EXPIRED");
    try {
      current((String)a.get("applicant_id"),Set.of("ADMIN","OPERATOR"));
      checkTask(control.row((String)a.get("task_id"),false),(String)a.get("applicant_id"),(String)a.get("grant_id"),(String)a.get("event_id"));
      if(decision.equals("APPROVE"))eligible((String)a.get("event_id"),(String)a.get("fingerprint"));
    }catch(ApiError ex){return terminal(a,"INVALIDATED");}
    String status=decision.equals("APPROVE")?"APPROVED":"REJECTED";Instant now=Instant.now();
    db.update("update agent_actions set status=?,version=version+1,approver_id=?,decision=?,decision_reason=?,decided_at=? where id=?",status,actor.userId(),decision,reason,Timestamp.from(now),id);
    audit.add(approver,"AGENT_ACTION_DECISION",id,reason,status);
    try { db.update("insert into agent_control_outbox(event_id,task_id,event_type,payload,occurred_at,status,next_attempt_at) values (?,?,?,? ,?,'PENDING',?)",UUID.randomUUID().toString(),a.get("task_id"),"agent.approval.decided",new tools.jackson.databind.ObjectMapper().writeValueAsString(Map.of("taskId",a.get("task_id"),"grantId",a.get("grant_id"),"actionId",id)),Timestamp.from(now),Timestamp.from(now)); }
    catch(Exception ex){throw new IllegalStateException(ex);}
    return view(action(id,false));
  }
  @Transactional(isolation=Isolation.READ_COMMITTED)
  Map<String,Object> execute(String id) {
    var a=lockedAction(id);
    if(a.get("receipt")!=null)return view(a);
    if(!"APPROVED".equals(a.get("status")))throw new ApiError(409,"ACTION_NOT_APPROVED");
    if(!((Timestamp)a.get("expires_at")).toInstant().isAfter(Instant.now()))return terminal(a,"EXPIRED");
    State.User applicant;
    try {
      var task=control.row((String)a.get("task_id"),false);
      applicant=current((String)a.get("applicant_id"),Set.of("ADMIN","OPERATOR"));
      String approver=(String)a.get("approver_id");if(approver==null || approver.equals(applicant.userId()))throw new ApiError(403,"FORBIDDEN");
      current(approver,Set.of("ADMIN"));checkTask(task,applicant.userId(),(String)a.get("grant_id"),(String)a.get("event_id"));
      String event=(String)a.get("event_id");
      var originals=db.queryForList("select aggregate_id from outbox_events where event_id=? for update",event);
      if(originals.size()!=1)throw new ApiError(409,"PREVIEW_CHANGED");
      String order=(String)originals.get(0).get("aggregate_id");
      db.queryForList("select id from seckill_orders where id=? for update",order);
      db.queryForList("select event_id from outbox_consumer_failures where event_id=? for update",event);
      db.queryForList("select event_id from compensation_tasks where event_id=? for update",event);
      eligible(event,(String)a.get("fingerprint"));
    }catch(ApiError ex){return terminal(a,"INVALIDATED");}
    var receipt=recovery.replay((String)a.get("event_id"),applicant,"Agent action "+id);
    if(!"QUEUED".equals(receipt.get("result")))throw new ApiError(409,"PREVIEW_CHANGED");
    db.update("update agent_actions set status='ACCEPTED',version=version+1,receipt='QUEUED',executed_at=? where id=?",Timestamp.from(Instant.now()),id);
    audit.add(applicant,"AGENT_ACTION_EXECUTE",id,"fixed replay","QUEUED");return view(action(id,false));
  }
  Map<String,Object> view(Map<String,Object> a) {
    Map<String,Object> v=new LinkedHashMap<>();
    v.put("actionId",a.get("id"));v.put("taskId",a.get("task_id"));v.put("eventId",a.get("event_id"));v.put("previewFingerprint",a.get("fingerprint"));v.put("applicantId",a.get("applicant_id"));v.put("approverId",a.get("approver_id"));v.put("reason",a.get("reason"));v.put("status",a.get("status"));v.put("version",a.get("version"));v.put("receipt",a.get("receipt")==null?null:Map.of("result",a.get("receipt")));v.put("expiresAt",((Timestamp)a.get("expires_at")).toInstant().toString());
    String verified="UNKNOWN";
    if("QUEUED".equals(a.get("receipt"))) {
      var rows=db.queryForList("select o.aggregate_id, i.event_id consumed, e.order_id applied from outbox_events o left join outbox_inbox i on i.event_id=o.event_id left join seckill_entitlements e on e.order_id=o.aggregate_id where o.event_id=?",a.get("event_id"));
      if(rows.size()==1 && rows.get(0).get("consumed")!=null && rows.get(0).get("applied")!=null)verified="VERIFIED";
    }
    v.put("verification",verified);return v;
  }
  List<Map<String,Object>> list(State.User actor) {
    if("ADMIN".equals(actor.role()))return db.queryForList("select * from agent_actions order by created_at desc limit 100").stream().map(this::view).toList();
    return db.queryForList("select * from agent_actions where applicant_id=? order by created_at desc limit 100",actor.userId()).stream().map(this::view).toList();
  }
}

@RestController
@ConditionalOnProperty(name={"ls.agent.enabled","ls.agent.actions.enabled"},havingValue="true")
class AgentActionApi {
  final AgentActionService actions;final State state;final AgentControlService control;final JdbcTemplate db;
  AgentActionApi(AgentActionService actions,State state,AgentControlService control,JdbcTemplate db){this.actions=actions;this.state=state;this.control=control;this.db=db;}
  State.User operator(HttpServletRequest r){var u=state.require(r);state.operator(u);return u;}
  @PostMapping("/internal/agent/v1/tasks/{taskId}/actions") Object propose(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String taskId,@RequestBody Map<String,Object> body){
    control.runtime(auth);AgentControlService.keys(body,"grantId","proposalKey","type","eventId","eventType","previewFingerprint","evidenceRefs");
    if(!"OUTBOX_REPLAY".equals(body.get("type")) || !"seckill.entitlement.requested".equals(body.get("eventType")) || !(body.get("evidenceRefs") instanceof List<?> refs) || refs.size()>20 || refs.stream().anyMatch(x->!(x instanceof String s) || s.isBlank() || s.length()>128))throw new ApiError(400,"INVALID_REQUEST");
    String evidence;try{evidence=new tools.jackson.databind.ObjectMapper().writeValueAsString(refs);}catch(Exception ex){throw new ApiError(400,"INVALID_REQUEST");}
    return actions.register(taskId,AgentControlService.required(body.get("grantId"),36),AgentControlService.required(body.get("proposalKey"),64),MqAgentTools.id(body.get("eventId")),AgentControlService.required(body.get("previewFingerprint"),64),evidence);
  }
  @PostMapping("/api/v1/ops/agent/actions") Object apply(HttpServletRequest r,@RequestBody Map<String,Object> body){return actions.apply(operator(r),body);}
  @PostMapping("/api/v1/ops/agent/actions/{id}/submit") Object submit(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object> body){return actions.submit(id,operator(r),body);}
  @GetMapping("/api/v1/ops/agent/actions/{id}") Object detail(HttpServletRequest r,@PathVariable String id){var user=operator(r);var a=actions.action(id,false);if(!"ADMIN".equals(user.role()) && !user.userId().equals(a.get("applicant_id")))throw new ApiError(404,"NOT_FOUND");return actions.view(a);}
  @GetMapping("/api/v1/ops/agent/actions") Object list(HttpServletRequest r){return Map.of("items",actions.list(operator(r)));}
  @PostMapping("/api/v1/ops/agent/actions/{id}/decision") Object decide(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object> body){return actions.decide(id,operator(r),body);}
  @PostMapping("/api/v1/ops/agent/actions/{id}/revoke") Object revoke(HttpServletRequest r,@PathVariable String id){return actions.revoke(id,operator(r));}
  @GetMapping("/internal/agent/v1/actions") Object ready(@RequestHeader(value="Authorization",required=false) String auth){actions.executor(auth);return Map.of("items",db.queryForList("select id from agent_actions where status='APPROVED' and expires_at>? order by decided_at limit 20",String.class,Timestamp.from(Instant.now())));}
  @GetMapping("/internal/agent/v1/actions/{id}") Object get(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String id){actions.executor(auth);return actions.view(actions.action(id,false));}
  @PostMapping("/internal/agent/v1/actions/{id}/execute") Object execute(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String id){actions.executor(auth);var result=actions.execute(id);return "ACCEPTED".equals(result.get("status"))?ResponseEntity.accepted().body(result):ResponseEntity.ok(result);}
}

@RestController
@ConditionalOnProperty(name="ls.agent.actions.enabled",havingValue="false",matchIfMissing=true)
class DisabledAgentActions {
  @RequestMapping({"/api/v1/ops/agent/actions", "/api/v1/ops/agent/actions/{id}", "/api/v1/ops/agent/actions/{id}/submit", "/api/v1/ops/agent/actions/{id}/decision", "/api/v1/ops/agent/actions/{id}/revoke", "/internal/agent/v1/tasks/{id}/actions", "/internal/agent/v1/actions", "/internal/agent/v1/actions/{id}", "/internal/agent/v1/actions/{id}/execute"})
  Object disabled(){throw new ApiError(404,"NOT_FOUND");}
}
