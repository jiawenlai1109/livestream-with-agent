package cn.livestream;

import static org.junit.jupiter.api.Assertions.*;

import cn.livestream.outbox.OutboxEvent;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class OperationsTest {
  @Autowired State state;
  @Autowired TradeService trade;
  @Autowired GiftRefundService refunds;
  @Autowired GiftSentHandler gifts;

  private State.User account(String role) {
    String id = UUID.randomUUID().toString();
    String username = id.replace("-", "");
    state.db.update("insert into accounts values (?,?,?,?)", id, username, "fixture", role);
    return new State.User(id, username, role);
  }

  @Test
  void anotherInstanceCanReadSessionAndObserveRevocation() {
    var user = account("VIEWER");
    String token = UUID.randomUUID().toString();
    state.remember(token, user, Instant.now().plusSeconds(60));
    var second = new State(state.db);
    assertEquals(user, second.token(token));
    assertEquals(
        0,
        state.db.queryForObject(
            "select count(*) from account_sessions where token_hash=?", Integer.class, token));
    second.revoke(token);
    assertNull(state.token(token));
  }

  @Test
  void refundBeforeGiftConsumptionSkipsLateIncome() {
    var viewer = account("VIEWER");
    var host = account("HOST");
    var op = account("OPERATOR");
    var admin = account("ADMIN");
    String room = state.id(), session = state.id();
    state.db.update(
        "insert into rooms values (?,?,?,null,'LIVE',?)", room, host.userId(), "M4", session);
    trade.tx.executeWithoutResult(
        status -> {
          trade.lock(viewer.userId());
          trade.change(viewer.userId(), 100, "RECHARGE", state.id(), Instant.now());
        });
    String order =
        (String)
            trade
                .createGift(
                    viewer.userId(), "refund-before-delivery", room, session, "rose", 1, "v1")
                .get("orderId");
    refunds.advance(order, "request", op, "test request");
    refunds.advance(order, "approve", admin, "test approval");
    var refund = refunds.advance(order, "execute", op, "test execution");
    assertEquals("REFUNDED", refund.get("status"));
    String payload =
        state.db.queryForObject(
            "select payload_json from outbox_events where"
                + " event_type='gift.sent' and aggregate_id=?",
            String.class,
            order);
    var late = new OutboxEvent(state.id(), "gift.sent", 1, order, Instant.now(), payload);
    trade.tx.executeWithoutResult(status -> gifts.handle(late));
    assertEquals(100, trade.wallet(viewer.userId()));
    assertEquals(
        0,
        state.db.queryForObject(
            "select count(*) from anchor_income where order_id=?", Integer.class, order));
    assertEquals(
        1,
        state.db.queryForObject(
            "select count(*) from wallet_ledger where business_id=?"
                + " and entry_type='GIFT_REFUND'",
            Integer.class,
            order));
  }
}
