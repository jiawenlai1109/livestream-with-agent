package cn.livestream;

import static cn.livestream.TradeService.ts;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
class GiftRefundService {
  private final TradeService trade;
  private final OperationsAudit audit;

  GiftRefundService(TradeService trade, OperationsAudit audit) {
    this.trade = trade;
    this.audit = audit;
  }

  Map<String, Object> advance(String orderId, String action, State.User actor, String reason) {
    trade.s.operator(actor);
    if (action.equals("approve") && !actor.role().equals("ADMIN"))
      throw new ApiError(403, "FORBIDDEN");
    return trade.tx.execute(
        status -> {
          var order = trade.one("select * from gift_orders where id=?", orderId);
          String sender = (String) order.get("user_id");
          trade.lock(sender);
          trade.one("select id from gift_orders where id=? for update", orderId);
          var rows =
              trade.db.queryForList(
                  "select * from gift_refunds where order_id=? for update", orderId);
          var refund = rows.isEmpty() ? null : rows.getFirst();
          String phase = refund == null ? "NONE" : (String) refund.get("status");
          Instant now = Instant.now();
          String result =
              switch (action) {
                case "request" -> request(orderId, phase, actor, now);
                case "approve" -> approve(orderId, phase, refund, actor, now);
                case "execute" -> execute(orderId, phase, order, sender, actor, now);
                default -> throw new ApiError(404, "NOT_FOUND");
              };
          audit.add(
              actor,
              "GIFT_REFUND_" + action.toUpperCase(java.util.Locale.ROOT),
              orderId,
              reason,
              result);
          // A concurrent retry can enter with an older consistent snapshot, before it waits for the
          // sender lock. Return the current row used for the state decision.
          return audit.view(
              trade.one("select * from gift_refunds where order_id=? for update", orderId));
        });
  }

  private String request(String id, String phase, State.User actor, Instant now) {
    if (!phase.equals("NONE")) return "ALREADY_REQUESTED";
    trade.db.update(
        "insert into gift_refunds(order_id,status,requested_by,updated_at) values"
            + " (?,'REQUESTED',?,?)",
        id,
        actor.userId(),
        ts(now));
    return "REQUESTED";
  }

  private String approve(
      String id, String phase, Map<String, Object> refund, State.User actor, Instant now) {
    if (List.of("APPROVED", "REFUNDED").contains(phase)) return "ALREADY_APPROVED";
    if (!phase.equals("REQUESTED")) throw new ApiError(409, "REFUND_NOT_REQUESTED");
    if (actor.userId().equals(refund.get("requested_by")))
      throw new ApiError(403, "SELF_APPROVAL_FORBIDDEN");
    trade.db.update(
        "update gift_refunds set status='APPROVED',approved_by=?,updated_at=? where order_id=?",
        actor.userId(),
        ts(now),
        id);
    return "APPROVED";
  }

  private String execute(
      String id,
      String phase,
      Map<String, Object> order,
      String sender,
      State.User actor,
      Instant now) {
    if (phase.equals("REFUNDED")) return "ALREADY_REFUNDED";
    if (!phase.equals("APPROVED")) throw new ApiError(409, "REFUND_NOT_APPROVED");
    long amount = ((Number) order.get("total_coins")).longValue();
    var debit =
        trade.one(
            "select id,delta_coins from wallet_ledger where user_id=? and entry_type='GIFT'"
                + " and business_id=?",
            sender,
            id);
    if (((Number) debit.get("delta_coins")).longValue() != -amount || amount <= 0)
      throw new ApiError(409, "REFUND_LEDGER_MISMATCH");
    trade.change(sender, amount, "GIFT_REFUND", id, now);
    String reversal =
        trade.db.queryForObject(
            "select id from wallet_ledger where user_id=?"
                + " and entry_type='GIFT_REFUND' and business_id=?",
            String.class,
            sender,
            id);
    trade.db.update(
        "update gift_refunds set status='REFUNDED',executed_by=?,amount_coins=?,"
            + " original_ledger_id=?,reversal_ledger_id=?,updated_at=? where order_id=?",
        actor.userId(),
        amount,
        debit.get("id"),
        reversal,
        ts(now),
        id);
    trade.db.update(
        "insert into anchor_income_reversals(order_id,amount_coins,created_at)"
            + " select order_id,-amount_coins,? from anchor_income where order_id=?",
        ts(now),
        id);
    trade.event(
        "gift.refunded",
        id,
        now,
        Map.of(
            "orderId",
            id,
            "amountCoins",
            amount,
            "originalLedgerId",
            debit.get("id"),
            "reversalLedgerId",
            reversal));
    return "REFUNDED";
  }
}
