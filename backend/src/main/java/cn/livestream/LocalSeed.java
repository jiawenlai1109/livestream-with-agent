package cn.livestream;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration
class LocalSeed {
  @Bean
  ApplicationRunner seed(State state, Environment env) {
    return args -> {
      if (!Boolean.parseBoolean(env.getProperty("LS_SEED_ENABLED", "false"))) return;
      for (String role : new String[] {"HOST", "OPERATOR", "ADMIN"}) {
        String name = env.getProperty("LS_SEED_" + role + "_USERNAME");
        String password = env.getProperty("LS_SEED_" + role + "_PASSWORD");
        if (role.equals("ADMIN") && name == null && password == null) continue;
        if (name == null
            || password == null
            || name.length() < 3
            || name.length() > 32
            || password.length() < 8
            || password.length() > 128)
          throw new IllegalStateException(
              "Enabled seed requires valid LS_SEED_" + role + "_USERNAME and _PASSWORD");
        if (state.user(name) == null)
          state.db.update(
              "insert into accounts values (?,?,?,?)",
              state.id(),
              name,
              state.hash(password),
              role);
        else if (!state.user(name).role().equals(role))
          throw new IllegalStateException(
              "Seed username already exists with a different role; refusing to promote");
      }
    };
  }
}
