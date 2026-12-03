package cn.livestream;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
class OperationsApi {
  private final State state;
  private final OperationsAudit audit;
  private final GiftRefundService refunds;
  private final DeliveryRecovery recovery;
  private final Reconciliation reconcile;

  OperationsApi(
      State state,
      OperationsAudit audit,
      GiftRefundService refunds,
      DeliveryRecovery recovery,
      Reconciliation reconcile) {
    this.state = state;
    this.audit = audit;
    this.refunds = refunds;
    this.recovery = recovery;
    this.reconcile = reconcile;
  }

  @GetMapping("/health/ready")
  Object ready() {
    try {
      state.db.queryForObject("select 1", Integer.class);
      return Map.of("status", "UP");
    } catch (org.springframework.dao.DataAccessException failure) {
      throw new ApiError(503, "DATABASE_UNAVAILABLE");
    }
  }

  @GetMapping("/ops/reliability/{kind}")
  Object list(
      HttpServletRequest request,
      @PathVariable String kind,
      @RequestParam(defaultValue = "0") int offset) {
    operator(request);
    if (offset < 0) throw new ApiError(400, "INVALID_REQUEST");
    String sql =
        switch (kind) {
          case "outbox" ->
              "select event_id,event_type,aggregate_id,status,attempts,next_attempt_at,last_error"
                  + " from outbox_events where status<>'SENT' order by occurred_at desc,event_id";
          case "dead" ->
              "select f.event_id,f.event_type,o.aggregate_id,f.attempts,f.last_error,f.updated_at,"
                  + " case when o.event_id is null then 'EXTERNAL' else 'DEAD' end status from"
                  + " outbox_consumer_failures f left join outbox_events o on o.event_id=f.event_id"
                  + " where f.attempts>=5 union all select"
                  + " event_id,event_type,aggregate_id,attempts,last_error, next_attempt_at,status"
                  + " from outbox_events where status='DEAD' order by 6 desc,1";
          case "compensation" ->
              "select"
                  + " c.event_id,o.event_type,o.aggregate_id,c.status,c.attempts,c.next_attempt_at,c.updated_at"
                  + " from compensation_tasks c join outbox_events o on o.event_id=c.event_id order"
                  + " by c.updated_at desc,c.event_id";
          case "issues" -> "select * from reconciliation_issues order by status,checked_at desc,id";
          case "audit" -> "select * from ops_audit order by created_at desc,id";
          case "refunds" -> "select * from gift_refunds order by updated_at desc,order_id";
          case "payment-review" ->
              "select id,campaign_id,status,review_status,reviewed_at from seckill_orders where"
                  + " review_status in ('UNKNOWN','NEEDS_MANUAL') order by reviewed_at desc,id";
          default -> throw new ApiError(404, "NOT_FOUND");
        };
    return Map.of(
        "items",
        state.db.queryForList(sql + " limit 50 offset ?", offset).stream()
            .map(audit::view)
            .toList());
  }

  @GetMapping("/ops/alerts")
  Object alerts(HttpServletRequest request) {
    operator(request);
    return Map.of(
        "deadConsumers", count("select count(*) from outbox_consumer_failures where attempts>=5"),
        "deadPublishers", count("select count(*) from outbox_events where status='DEAD'"),
        "manualCompensations",
            count("select count(*) from compensation_tasks where status='MANUAL'"),
        "openDifferences", count("select count(*) from reconciliation_issues where status='OPEN'"),
        "paymentReviews",
            count("select count(*) from seckill_orders where review_status='NEEDS_MANUAL'"));
  }

  @GetMapping("/ops/orders/{kind}/{id}")
  Object order(HttpServletRequest request, @PathVariable String kind, @PathVariable String id) {
    operator(request);
    String sql =
        switch (kind) {
          case "gift" ->
              "select g.id,g.user_id,g.room_id,g.total_coins,g.created_at,"
                  + " coalesce(f.status,'COMPLETED') status from gift_orders g left join"
                  + " gift_refunds f on f.order_id=g.id where g.id=?";
          case "recharge" ->
              "select id,user_id,payable_fen,credited_coins,status,created_at,pay_by from"
                  + " recharge_orders where id=?";
          case "seckill" ->
              "select id,user_id,campaign_id,reservation_id,amount_fen,currency,status,"
                  + " created_at,pay_by,review_status from seckill_orders where id=?";
          default -> throw new ApiError(404, "NOT_FOUND");
        };
    return state.db.queryForList(sql, identifier(id, 36)).stream()
        .findFirst()
        .map(audit::view)
        .orElseThrow(() -> new ApiError(404, "NOT_FOUND"));
  }

  @PostMapping("/ops/outbox/{id}/replay")
  Object replay(
      HttpServletRequest request, @PathVariable String id, @RequestBody Map<String, Object> input) {
    var actor = operator(request);
    return recovery.replay(identifier(id, 100), actor, reason(input));
  }

  @PostMapping("/ops/reconciliation/run")
  Object reconcile(HttpServletRequest request, @RequestBody Map<String, Object> input) {
    return reconcile.run(operator(request), reason(input));
  }

  @PostMapping("/ops/reconciliation/{id}/claim")
  Object claim(
      HttpServletRequest request, @PathVariable String id, @RequestBody Map<String, Object> input) {
    var actor = operator(request);
    return reconcile.claim(identifier(id, 36), actor, reason(input));
  }

  @PostMapping("/ops/gift-refunds/{id}/{action}")
  Object refund(
      HttpServletRequest request,
      @PathVariable String id,
      @PathVariable String action,
      @RequestBody Map<String, Object> input) {
    var actor = operator(request);
    return refunds.advance(identifier(id, 36), action, actor, reason(input));
  }

  private State.User operator(HttpServletRequest request) {
    var actor = state.require(request);
    state.operator(actor);
    return actor;
  }

  private long count(String sql) {
    return state.db.queryForObject(sql, Long.class);
  }

  private String reason(Map<String, Object> input) {
    if (input.size() != 1
        || !(input.get("reason") instanceof String value)
        || value.isBlank()
        || value.length() > 200) throw new ApiError(400, "INVALID_REQUEST");
    return value.strip();
  }

  private String identifier(String value, int max) {
    if (value.isBlank() || value.length() > max) throw new ApiError(400, "INVALID_REQUEST");
    return value;
  }
}
