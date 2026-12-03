package cn.livestream;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

interface CampaignRedisLimiter {
  boolean allow(String userId);
}

interface CampaignPublicCache {
  String get();

  void put(String value);

  void evict();
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ls.campaign.redis.enabled", havingValue = "true")
class CampaignRedisConfiguration {
  private static final DefaultRedisScript<Long> LIMIT =
      new DefaultRedisScript<>(
          "local count = redis.call('INCR', KEYS[1]); "
              + "if count == 1 then redis.call('PEXPIRE', KEYS[1], 1000) end; "
              + "if count <= 20 then return 1 else return 0 end",
          Long.class);

  @Bean
  LettuceConnectionFactory campaignRedisConnectionFactory(
      @Value("${ls.campaign.redis.host:127.0.0.1}") String host,
      @Value("${ls.campaign.redis.port:16379}") int port) {
    var options =
        ClientOptions.builder()
            .socketOptions(SocketOptions.builder().connectTimeout(Duration.ofMillis(150)).build())
            .build();
    var client =
        LettuceClientConfiguration.builder()
            .clientOptions(options)
            .commandTimeout(Duration.ofMillis(150))
            .shutdownTimeout(Duration.ZERO)
            .build();
    return new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port), client);
  }

  @Bean
  StringRedisTemplate campaignRedisTemplate(
      LettuceConnectionFactory campaignRedisConnectionFactory) {
    return new StringRedisTemplate(campaignRedisConnectionFactory);
  }

  @Bean
  CampaignRedisLimiter campaignRedisLimiter(StringRedisTemplate campaignRedisTemplate) {
    return user -> {
      Long allowed =
          campaignRedisTemplate.execute(LIMIT, List.of("livestream:campaign:rate:" + user));
      if (allowed == null) throw new IllegalStateException("Redis rate limit returned no result");
      return allowed == 1L;
    };
  }

  @Bean
  CampaignPublicCache campaignPublicCache(StringRedisTemplate template) {
    return new CampaignPublicCache() {
      private static final String KEY = "livestream:campaign:public:v1";

      public String get() {
        return template.opsForValue().get(KEY);
      }

      public void put(String value) {
        template.opsForValue().set(KEY, value, Duration.ofSeconds(1));
      }

      public void evict() {
        template.delete(KEY);
      }
    };
  }
}
