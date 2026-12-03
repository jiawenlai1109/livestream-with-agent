package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

@EnabledIfEnvironmentVariable(named="P23_RABBIT_TEST",matches="1")
class MqAgentRabbitTest {
  @Test void passiveTelemetryAndUnavailableQueue() throws Exception {
    String port=System.getenv().getOrDefault("P23_RABBIT_PORT","59136");
    assertTrue(port.matches("[0-9]{1,5}") && Integer.parseInt(port)>0 && Integer.parseInt(port)<=65535);
    String password=System.getenv("P23_RABBIT_PASSWORD"); assertNotNull(password);
    var factory=new CachingConnectionFactory("127.0.0.1",Integer.parseInt(port));
    factory.setUsername("agent_test"); factory.setPassword(password);
    var beans=new StaticListableBeanFactory(); beans.addBean("rabbit",factory);
    var provider=beans.getBeanProvider(ConnectionFactory.class);
    String queue="p23-fixture-"+UUID.randomUUID();
    var connection=factory.createConnection(); var channel=connection.createChannel(false);
    try {
      channel.queueDeclare(queue,false,false,true,Map.of());
      var disabled=new MqAgentTools.Metrics(provider,false,List.of(queue));
      assertTrue(disabled.query(Map.of(),20,null).toString().contains("disabled"));
      var ready=new MqAgentTools.Metrics(provider,true,List.of(queue)).query(Map.of(),20,null);
      assertTrue(ready.toString().contains("available=true"));
      var noFactory=new StaticListableBeanFactory();
      assertTrue(new MqAgentTools.Metrics(noFactory.getBeanProvider(ConnectionFactory.class),true,List.of(queue)).query(Map.of(),20,null).toString().contains("available=false"));
      var metrics=new MqAgentTools.Metrics(provider,true,List.of(queue,queue+"-missing"));
      String result=metrics.query(Map.of(),20,null).toString();
      assertTrue(result.contains("ready_messages=0")); assertTrue(result.contains("consumers=0"));
      assertTrue(result.contains("available=false")); assertFalse(result.contains(password));
      assertThrows(IllegalArgumentException.class,()->metrics.query(Map.of("queue",queue),20,null));
    } finally { channel.queueDelete(queue); channel.close(); connection.close(); factory.destroy(); }
  }
}
