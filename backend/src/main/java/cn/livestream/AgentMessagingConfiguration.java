package cn.livestream;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.*;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="ls.agent.messaging.enabled",havingValue="true")
class AgentMessagingConfiguration {
 @Bean TopicExchange agentExchange(){return new TopicExchange("livestream.agent.events",true,false);}
 @Bean DirectExchange agentDeadExchange(){return new DirectExchange("livestream.agent.dead",true,false);}
 @Bean Queue agentIngress(){return QueueBuilder.durable("livestream.agent.ingress.v1").deadLetterExchange("livestream.agent.dead").deadLetterRoutingKey("failed").build();}
 @Bean Queue agentDeadQueue(){return QueueBuilder.durable("livestream.agent.ingress.v1.failed").build();}
 @Bean Binding agentBinding(Queue agentIngress,TopicExchange agentExchange){return BindingBuilder.bind(agentIngress).to(agentExchange).with("agent.#");}
 @Bean Binding agentDeadBinding(Queue agentDeadQueue,DirectExchange agentDeadExchange){return BindingBuilder.bind(agentDeadQueue).to(agentDeadExchange).with("failed");}
 static RabbitTemplate agentRabbitTemplate(ConnectionFactory factory){
   if (!(factory instanceof CachingConnectionFactory c)) throw new IllegalStateException("Publisher confirms required");
   c.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED); c.setPublisherReturns(true);
   RabbitTemplate t=new RabbitTemplate(factory);t.setMandatory(true);t.setReturnsCallback(x->{});return t;
 }
}
@Component
@ConditionalOnProperty(name="ls.agent.messaging.enabled",havingValue="true")
class AgentOutboxRelay {
 final JdbcTemplate db; final RabbitTemplate rabbit; final String exchange; final ObjectMapper json=new ObjectMapper();
 @org.springframework.beans.factory.annotation.Autowired
 AgentOutboxRelay(JdbcTemplate db,ConnectionFactory factory){this(db,AgentMessagingConfiguration.agentRabbitTemplate(factory),"livestream.agent.events");}
 AgentOutboxRelay(JdbcTemplate db,RabbitTemplate rabbit,String exchange){this.db=db;this.rabbit=rabbit;this.exchange=exchange;}
 @Scheduled(fixedDelayString="${ls.agent.messaging.poll-delay-ms:1000}")
 void poll(){
   Instant now=Instant.now();
   for (String id:db.queryForList("select event_id from agent_control_outbox where status='PENDING' and next_attempt_at<=? and (lease_until is null or lease_until<?) order by occurred_at limit 40",String.class,Timestamp.from(now),Timestamp.from(now))) publish(id);
 }
 void publish(String id){
   Instant now=Instant.now();String token=UUID.randomUUID().toString();
   if(db.update("update agent_control_outbox set lease_token=?,lease_until=? where event_id=? and status='PENDING' and (lease_until is null or lease_until<?)",token,Timestamp.from(now.plusSeconds(30)),id,Timestamp.from(now))==0)return;
   try {
     var row=db.queryForMap("select * from agent_control_outbox where event_id=? and lease_token=?",id,token);
     var payload=json.readTree((String)row.get("payload"));
     var envelope=Map.of("eventId",id,"eventType",row.get("event_type"),"version",1,"aggregateId",row.get("task_id"),"occurredAt",((Timestamp)row.get("occurred_at")).toInstant().toString(),"payload",payload);
     var props=new MessageProperties();props.setContentType("application/json");props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
     var correlation=new CorrelationData(id);rabbit.send(exchange,(String)row.get("event_type"),new Message(json.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8),props),correlation);
     var confirm=correlation.getFuture().get(5,TimeUnit.SECONDS);
     if(!confirm.isAck() || correlation.getReturned()!=null) throw new IllegalStateException("Publish not confirmed or returned");
     db.update("update agent_control_outbox set status='SENT',lease_token=null,lease_until=null where event_id=? and lease_token=?",id,token);
   }catch(Exception e){db.update("update agent_control_outbox set status=case when attempts+1>=10 then 'DEAD' else 'PENDING' end,attempts=attempts+1,lease_token=null,lease_until=null,next_attempt_at=? where event_id=? and lease_token=?",Timestamp.from(Instant.now().plusSeconds(30)),id,token);}
 }
}


