package cn.livestream;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Fixed, bounded aggregate queries only. Authorization is enforced by the gateway. */
@Component
public class BizAgentReadTool implements AgentReadTool {
  private final JdbcTemplate db;
  public BizAgentReadTool(JdbcTemplate db) { this.db = db; }
  @Override public String toolId() { return "get_business_metrics"; }
  private long sum(String sql, Timestamp from, Timestamp to) {
    Number value = db.queryForObject(sql, Number.class, from, to);
    return value == null ? 0 : value.longValue();
  }
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  @Override public Map<String, Object> query(Map<String, Object> filters, int pageSize, String cursor) {
    return run(filters, pageSize, cursor, true);
  }
  private Map<String, Object> run(Map<String, Object> filters, int pageSize, String cursor, boolean details) {
    if (filters == null || !filters.keySet().equals(java.util.Set.of("from", "to")) || pageSize < 1 || cursor != null && !cursor.isEmpty())
      throw new IllegalArgumentException("Expected from/to only and no cursor");
    Instant start = parse(filters.get("from")), end = parse(filters.get("to"));
    if (!end.isAfter(start) || Duration.between(start, end).compareTo(Duration.ofDays(31)) > 0)
      throw new IllegalArgumentException("Window must be positive and at most 31 days");
    Timestamp f = Timestamp.from(start), t = Timestamp.from(end);
    Map<String,Object> m = new LinkedHashMap<>();
    for (String kind : List.of("gift", "recharge", "seckill"))
      m.put(kind + "_orders_created", sum("select count(*) from " + kind + "_orders where created_at>=? and created_at<?", f,t));
    long gift = sum("select coalesce(sum(total_coins),0) from gift_orders where created_at>=? and created_at<?",f,t);
    long refund = sum("select coalesce(sum(delta_coins),0) from wallet_ledger where entry_type='GIFT_REFUND' and created_at>=? and created_at<?",f,t);
    long income = sum("select coalesce(sum(amount_coins),0) from anchor_income where created_at>=? and created_at<?",f,t);
    long reversal = sum("select coalesce(sum(amount_coins),0) from anchor_income_reversals where created_at>=? and created_at<?",f,t);
    m.put("gift_gross_coins", gift); m.put("gift_refund_coins", refund); m.put("gift_net_coins",gift-refund);
    m.put("host_gross_income_coins",income); m.put("host_income_reversal_coins",reversal); m.put("host_net_income_coins",income+reversal);
    // The payment transition and its outbox event commit atomically in the business service.
    String paid = " from %s o join (select aggregate_id,min(occurred_at) paid_at from outbox_events where event_type='%s' group by aggregate_id) p on p.aggregate_id=o.id where o.status='PAID' and p.paid_at>=? and p.paid_at<?";
    String recharge = paid.formatted("recharge_orders", "payment.recharge.succeeded");
    String seckill = paid.formatted("seckill_orders", "seckill.entitlement.requested") + " and o.currency='CNY'";
    long rechargeMissing = db.queryForObject("select count(*) from recharge_orders o where o.status='PAID' and not exists (select 1 from outbox_events e where e.aggregate_id=o.id and e.event_type='payment.recharge.succeeded')", Long.class);
    long seckillMissing = db.queryForObject("select count(*) from seckill_orders o where o.status='PAID' and o.currency='CNY' and not exists (select 1 from outbox_events e where e.aggregate_id=o.id and e.event_type='seckill.entitlement.requested')", Long.class);
    m.put("recharge_paid_order_count", rechargeMissing == 0 ? sum("select count(*)"+recharge,f,t) : null);
    m.put("recharge_paid_fen", rechargeMissing == 0 ? sum("select coalesce(sum(o.payable_fen),0)"+recharge,f,t) : null);
    m.put("seckill_paid_order_count", seckillMissing == 0 ? sum("select count(*)"+seckill,f,t) : null);
    m.put("seckill_paid_gmv_fen", seckillMissing == 0 ? sum("select coalesce(sum(o.amount_fen),0)"+seckill,f,t) : null);
    m.put("seckill_channel_refund_fen",sum("select coalesce(sum(amount_fen),0) from seckill_refunds where status='REFUNDED' and currency='CNY' and confirmed_at>=? and confirmed_at<?",f,t));
    var item = new LinkedHashMap<String,Object>();
    item.put("from",start.toString()); item.put("to",end.toString()); item.put("metrics",m);
    item.put("missingPaidEvents", Map.of("recharge",rechargeMissing,"seckillCny",seckillMissing));
    if (details) {
      var ranking = db.queryForList("select host_id, sum(amount) net_coins from (select host_id,amount_coins amount from anchor_income where created_at>=? and created_at<? union all select a.host_id,r.amount_coins amount from anchor_income_reversals r join anchor_income a on a.order_id=r.order_id where r.created_at>=? and r.created_at<?) x group by host_id order by net_coins desc,host_id asc limit 10",Timestamp.from(start),Timestamp.from(end),Timestamp.from(start),Timestamp.from(end));
      item.put("rankings", Map.of("hosts_by_net_income_coins",ranking));
      var series = new java.util.ArrayList<Map<String,Object>>();
      Instant point = start;
      while (point.isBefore(end)) {
        var dayEnd = point.atZone(java.time.ZoneOffset.UTC).toLocalDate().plusDays(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
        if (dayEnd.isAfter(end)) dayEnd=end;
        var day = run(Map.of("from",point.toString(),"to",dayEnd.toString()),pageSize,null,false);
        @SuppressWarnings("unchecked") var row = ((List<Map<String,Object>>) day.get("items")).get(0);
        series.add(row); point=dayEnd;
      }
      item.put("series",series);
    }
    return Map.of("items",List.of(item),"complete",rechargeMissing == 0 && seckillMissing == 0);
  }
  private static Instant parse(Object value) {
    if (!(value instanceof String s) || !s.endsWith("Z")) throw new IllegalArgumentException("UTC RFC3339 timestamp required");
    try { return Instant.parse(s); } catch (RuntimeException e) { throw new IllegalArgumentException("UTC RFC3339 timestamp required",e); }
  }
}
