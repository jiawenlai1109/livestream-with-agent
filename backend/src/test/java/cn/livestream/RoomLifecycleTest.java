package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;

import jakarta.servlet.http.Cookie;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"ls.messaging.enabled=false", "ls.campaign.expiry-delay-ms=3600000"})
class RoomLifecycleTest {
  @Autowired State state;
  @Autowired SocketHub hub;
  @Autowired CouponService coupons;
  @Autowired TransactionTemplate tx;

  MockHttpServletRequest request(String token) {
    var q = new MockHttpServletRequest();
    q.setCookies(new Cookie("LS_SESSION", token));
    return q;
  }

  @Test
  void independentControllersSerializeLifecycleAndEnforceUniqueActiveSession() throws Exception {
    String suffix = UUID.randomUUID().toString().substring(0, 24);
    String host = state.id(), operator = state.id(), room = state.id();
    state.db.update("insert into accounts values (?,?,?,?)", host, "h" + suffix, "hash", "HOST");
    state.db.update("insert into accounts values (?,?,?,?)", operator, "o" + suffix, "hash", "OPERATOR");
    state.db.update("insert into rooms values (?,?,?,?,?,?)", room, host, "race", null, "OFFLINE", null);
    state.remember("host" + suffix, state.user("h" + suffix), Instant.now().plusSeconds(300));
    state.remember("op" + suffix, state.user("o" + suffix), Instant.now().plusSeconds(300));
    var hostRequest = request("host" + suffix);
    var opRequest = request("op" + suffix);
    var firstApi = new Api(state, hub, coupons, tx);
    var secondApi = new Api(state, hub, coupons, tx);
    var gate = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Callable<Integer> start1 = () -> start(gate, firstApi, room, hostRequest);
      Callable<Integer> start2 = () -> start(gate, secondApi, room, hostRequest);
      var a = pool.submit(start1);
      var b = pool.submit(start2);
      gate.countDown();
      assertEquals(java.util.Set.of(201, 409), java.util.Set.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)));
      String oldSid = state.room(room).sessionId();
      assertEquals(1, active(room));
      assertThrows(DuplicateKeyException.class, () -> state.db.update(
          "insert into live_sessions(id,room_id,started_at,ended_at) values (?,?,?,?)",
          state.id(), room, Timestamp.from(Instant.now()), null));
      firstApi.stop(room, oldSid, hostRequest);

      var race = new CountDownLatch(1);
      var starting = pool.submit(() -> start(race, firstApi, room, hostRequest));
      var suspending = pool.submit(() -> {
        race.await();
        return secondApi.suspend(room, Map.of("reason", "test"), opRequest).getStatusCode().value();
      });
      race.countDown();
      assertTrue(java.util.Set.of(201, 409).contains(starting.get(10, TimeUnit.SECONDS)));
      assertEquals(204, suspending.get(10, TimeUnit.SECONDS));
      assertEquals("SUSPENDED", state.room(room).status());
      assertNull(state.room(room).sessionId());
      assertEquals(0, active(room));

      secondApi.unsuspend(room, opRequest);
      assertEquals(201, firstApi.start(room, Map.of(), hostRequest).getStatusCode().value());
      String current = state.room(room).sessionId();
      ApiError stale = assertThrows(ApiError.class, () -> secondApi.stop(room, oldSid, hostRequest));
      assertEquals(409, stale.status);
      assertEquals(current, state.room(room).sessionId());
      assertEquals(1, active(room));
    }
  }

  int start(CountDownLatch gate, Api api, String room, MockHttpServletRequest request) throws Exception {
    gate.await();
    try {
      return api.start(room, Map.of(), request).getStatusCode().value();
    } catch (ApiError e) {
      if (e.status != 409) throw e;
      return e.status;
    }
  }

  int active(String room) {
    return state.db.queryForObject("select count(*) from live_sessions where room_id=? and ended_at is null", Integer.class, room);
  }
}

