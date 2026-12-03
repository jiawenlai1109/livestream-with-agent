package cn.livestream;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Run against an isolated MySQL schema only. */
@EnabledIfEnvironmentVariable(named = "LS_TEST_MYSQL_URL", matches = ".+")
class RoomLifecycleMySqlTest extends RoomLifecycleTest {
  @DynamicPropertySource
  static void database(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url", () -> System.getenv("LS_TEST_MYSQL_URL"));
    r.add("spring.datasource.username", () -> System.getenv("LS_TEST_MYSQL_USER"));
    r.add("spring.datasource.password", () -> System.getenv("LS_TEST_MYSQL_PASSWORD"));
  }
}
