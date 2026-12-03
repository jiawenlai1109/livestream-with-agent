package cn.livestream.outbox;

import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "ls.messaging.enabled", havingValue = "true")
public class MessagingConfiguration {
  @Bean
  TopicExchange livestreamExchange() {
    return new TopicExchange("livestream.events", true, false);
  }

  @Bean
  DirectExchange livestreamDeadExchange() {
    return new DirectExchange("livestream.dead", true, false);
  }

  @Bean
  Queue livestreamQueue() {
    return QueueBuilder.durable("livestream.m2")
        .deadLetterExchange("livestream.dead")
        .deadLetterRoutingKey("failed")
        .build();
  }

  @Bean
  Queue livestreamDeadQueue() {
    return QueueBuilder.durable("livestream.m2.failed").build();
  }

  @Bean
  Binding giftBinding(Queue livestreamQueue, TopicExchange livestreamExchange) {
    return BindingBuilder.bind(livestreamQueue).to(livestreamExchange).with("gift.sent");
  }

  @Bean
  Binding giftRefundedBinding(Queue livestreamQueue, TopicExchange livestreamExchange) {
    return BindingBuilder.bind(livestreamQueue).to(livestreamExchange).with("gift.refunded");
  }

  @Bean
  Binding paymentBinding(Queue livestreamQueue, TopicExchange livestreamExchange) {
    return BindingBuilder.bind(livestreamQueue)
        .to(livestreamExchange)
        .with("payment.recharge.succeeded");
  }

  @Bean
  Binding reservationBinding(Queue livestreamQueue, TopicExchange livestreamExchange) {
    return BindingBuilder.bind(livestreamQueue).to(livestreamExchange).with("seckill.reservation.created");
  }

  @Bean
  Binding entitlementBinding(Queue livestreamQueue, TopicExchange livestreamExchange) {
    return BindingBuilder.bind(livestreamQueue).to(livestreamExchange).with("seckill.entitlement.requested");
  }

  @Bean
  Binding deadBinding(Queue livestreamDeadQueue, DirectExchange livestreamDeadExchange) {
    return BindingBuilder.bind(livestreamDeadQueue).to(livestreamDeadExchange).with("failed");
  }

  @Bean
  RabbitTemplate outboxRabbitTemplate(ConnectionFactory factory) {
    if (!(factory instanceof CachingConnectionFactory caching))
      throw new IllegalStateException("Publisher confirms require CachingConnectionFactory");
    caching.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
    caching.setPublisherReturns(true);
    RabbitTemplate template = new RabbitTemplate(factory);
    template.setMandatory(true);
    template.setReturnsCallback(returned -> {});
    return template;
  }

  @Bean
  SimpleRabbitListenerContainerFactory outboxListenerFactory(ConnectionFactory factory,
      @org.springframework.beans.factory.annotation.Value("${ls.messaging.consumer-concurrency:1}") int consumers,
      @org.springframework.beans.factory.annotation.Value("${ls.messaging.prefetch:16}") int prefetch) {
    SimpleRabbitListenerContainerFactory result = new SimpleRabbitListenerContainerFactory();
    result.setConnectionFactory(factory);
    result.setAcknowledgeMode(AcknowledgeMode.MANUAL);
    result.setConcurrentConsumers(Math.max(1, consumers));
    result.setPrefetchCount(Math.max(1, prefetch));
    result.setMissingQueuesFatal(false);
    return result;
  }
}
