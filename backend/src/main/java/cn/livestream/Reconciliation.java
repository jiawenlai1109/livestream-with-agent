package cn.livestream;

import static cn.livestream.TradeService.ts;

import java.time.Instant;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class Reconciliation {
  private static final Logger log = LoggerFactory.getLogger(Reconciliation.class);
  private static final String WALLET =
      """
      select ids.user_id,coalesce(l.net,0),coalesce(w.balance_coins,0)
      from (select user_id from wallets union select user_id from wallet_ledger) ids
      left join wallets w on w.user_id=ids.user_id
      left join (select user_id,sum(delta_coins) net from wallet_ledger group by user_id) l on l.user_id=ids.user_id
      where coalesce(l.net,0)<>coalesce(w.balance_coins,0)
      """;
  private static final String PAYMENTS =
      """
      select o.id,case when o.order_state='PAID' then 1 else 0 end,count(distinct p.provider_payment_id)
      from (select id,payable_fen amount_fen,status order_state from recharge_orders
            union all select id,amount_fen,status from seckill_orders) o
      left join payment_notifications p on p.order_id=o.id and p.outcome='OK' and p.result='SUCCEEDED'
          and p.amount_fen=o.amount_fen and p.currency='CNY'
          and not exists(select 1 from seckill_refunds f where f.provider_payment_id=p.provider_payment_id)
      group by o.id,o.order_state
      having count(distinct p.provider_payment_id)<>case when o.order_state='PAID' then 1 else 0 end
      """;
  private static final String INVENTORY =
      """
      select c.id,c.total_stock,c.available_stock+coalesce(r.reserved,0)
      from campaigns c left join (select campaign_id,count(*) reserved from campaign_reservations
           where state in ('RESERVED','ORDERED','CONSUMED') group by campaign_id) r on r.campaign_id=c.id
      where c.available_stock<0 or c.total_stock<>c.available_stock+coalesce(r.reserved,0)
      """;
  private static final String INCOME =
      """
      select g.id,case when f.status='REFUNDED' then 0 else g.total_coins end,
             coalesce(a.amount_coins,0)+coalesce(r.amount_coins,0)
      from gift_orders g left join gift_refunds f on g.id=f.order_id
      left join anchor_income a on g.id=a.order_id left join anchor_income_reversals r on g.id=r.order_id
      where g.created_at<=? and (case when f.status='REFUNDED' then 0 else g.total_coins end)
             <>coalesce(a.amount_coins,0)+coalesce(r.amount_coins,0)
        and (a.order_id is not null or not exists (
          select 1 from outbox_events o
          left join outbox_inbox i on i.event_id=o.event_id
          left join outbox_consumer_failures e on e.event_id=o.event_id
          where o.event_type='gift.sent' and o.aggregate_id=g.id and o.status in ('PENDING','SENT')
            and i.event_id is null and coalesce(e.attempts,0)<5
        ))
      """;
  private final State state;
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final OperationsAudit audit;

  Reconciliation(State state, TransactionTemplate tx, OperationsAudit audit) {
    this.state = state;
    this.db = state.db;
    this.tx = tx;
    this.audit = audit;
  }

  @Scheduled(
      fixedDelayString = "${ls.ops.reconcile-ms:60000}",
      initialDelayString = "${ls.ops.reconcile-ms:60000}")
  void scheduled() {
    run(null, null);
  }

  Map<String, Integer> run(State.User actor, String reason) {
    return tx.execute(
        status -> {
          db.queryForObject(
              "select job_name from ops_job_locks where job_name='RECONCILE' for update",
              String.class);
          Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
          int discrepancies =
              check("WALLET", WALLET, now)
                  + check("PAYMENT", PAYMENTS, now)
                  + check("INVENTORY", INVENTORY, now)
                  + check("GIFT_INCOME", INCOME, now, ts(now.minusSeconds(120)));
          db.update(
              "update reconciliation_issues set status='RESOLVED',checked_at=?"
                  + " where status='OPEN' and checked_at<?",
              ts(now),
              ts(now));
          if (actor != null) audit.add(actor, "RECONCILE", "ALL", reason, "COMPLETED");
          return Map.of("open", discrepancies);
        });
  }

  private record Difference(String subject, String expected, String actual) {}

  private int check(String type, String sql, Instant now, Object... params) {
    var differences =
        db.query(
            sql,
            (row, n) -> new Difference(row.getString(1), row.getString(2), row.getString(3)),
            params);
    for (var difference : differences) {
      var issues =
          db.queryForList(
              "select status from reconciliation_issues where issue_type=? and subject_id=?",
              String.class,
              type,
              difference.subject());
      if (issues.isEmpty()) {
        db.update(
            "insert into"
                + " reconciliation_issues(id,issue_type,subject_id,expected_value,actual_value,status,"
                + " first_seen_at,checked_at) values (?,?,?,?,?,'OPEN',?,?)",
            state.id(),
            type,
            difference.subject(),
            difference.expected(),
            difference.actual(),
            ts(now),
            ts(now));
      } else {
        db.update(
            "update reconciliation_issues set"
                + " expected_value=?,actual_value=?,status='OPEN',checked_at=? where issue_type=?"
                + " and subject_id=?",
            difference.expected(),
            difference.actual(),
            ts(now),
            type,
            difference.subject());
      }
      if (issues.isEmpty() || !issues.getFirst().equals("OPEN"))
        log.warn("Reconciliation issue {} for {}", type, difference.subject());
    }
    return differences.size();
  }

  Map<String, Object> claim(String id, State.User actor, String reason) {
    return tx.execute(
        status -> {
          if (db.update(
                  "update reconciliation_issues set assignee_id=? where id=? and status='OPEN'",
                  actor.userId(),
                  id)
              == 0) throw new ApiError(409, "ISSUE_NOT_OPEN");
          audit.add(actor, "RECONCILIATION_CLAIM", id, reason, "CLAIMED");
          return audit.view(db.queryForMap("select * from reconciliation_issues where id=?", id));
        });
  }
}
