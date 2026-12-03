package cn.livestream;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** Emits only bounded pointers to explicitly DEAD outbox records, for a pre-authorized MQ task. */
@Service
@ConditionalOnProperty(name={"ls.agent.enabled","ls.agent.anomaly.enabled"},havingValue="true")
class AgentAnomalySampler {
  private final JdbcTemplate db; private final AgentControlService control; private final ObjectMapper json=new ObjectMapper();
  AgentAnomalySampler(JdbcTemplate db,AgentControlService control){this.db=db;this.control=control;}
  @Transactional
  int sample(String taskId, int limit) {
    if (taskId==null || taskId.isBlank()) return 0;
    var task=control.row(taskId,true);
    control.authorized(taskId);
    if (!"MQ".equals(task.get("domain"))) return 0;
    int n=Math.clamp(limit,1,20); Instant now=Instant.now();
    var ids=db.queryForList("select o.event_id from outbox_events o where o.status='DEAD' and o.occurred_at>=? and not exists (select 1 from agent_signal_cases c where c.task_id=? and c.source_event_id=o.event_id) order by o.occurred_at,o.event_id limit ?",String.class,Timestamp.from(now.minusSeconds(7*86400)),taskId,n);
    int inserted=0;
    for (String id:ids) {
      try { db.update("insert into agent_signal_cases(task_id,source_event_id,created_at) values(?,?,?)",taskId,id,Timestamp.from(now)); }
      catch (DuplicateKeyException duplicate) { continue; }
      var payload=Map.of("taskId",taskId,"grantId",task.get("grant_id"),"caseKey","outbox:"+id,"sourceEventId",id,"signalVersion",1,"kind","outbox_dead");
      String content; try { content=json.writeValueAsString(payload); } catch(Exception e) { throw new IllegalStateException(e); }
      db.update("insert into agent_control_outbox(event_id,task_id,event_type,payload,occurred_at,status,next_attempt_at) values (?,?,?, ?,?,'PENDING',?)",UUID.randomUUID().toString(),taskId,"agent.signal.queue_anomaly",content,Timestamp.from(now),Timestamp.from(now));
      inserted++;
    }
    return inserted;
  }
}
@Component
@org.springframework.scheduling.annotation.EnableScheduling
@ConditionalOnProperty(name={"ls.agent.enabled","ls.agent.anomaly.enabled"},havingValue="true")
class AgentAnomalySchedule {
  private final AgentAnomalySampler sampler; private final String taskId; private final int limit;
  AgentAnomalySchedule(AgentAnomalySampler sampler,@Value("${ls.agent.anomaly.task-id:}") String taskId,@Value("${ls.agent.anomaly.batch-size:10}") int limit){this.sampler=sampler;this.taskId=taskId;this.limit=limit;}
  @Scheduled(fixedDelayString="${ls.agent.anomaly.poll-delay-ms:60000}")
  void poll(){sampler.sample(taskId,limit);}
}
