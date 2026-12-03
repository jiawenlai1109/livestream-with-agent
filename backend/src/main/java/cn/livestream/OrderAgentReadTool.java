package cn.livestream;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Explicit order-scoped, bounded, read-only evidence. */
@Component
public class OrderAgentReadTool implements AgentReadTool {
  private final JdbcTemplate db;
  public OrderAgentReadTool(JdbcTemplate db) { this.db = db; }
  public String toolId() { return "get_order_diagnostics"; }
  private List<Map<String,Object>> rows(String sql, String id) {
    return db.query(sql + " limit 101", (rs, n) -> {
      Map<String,Object> row = new LinkedHashMap<>();
      var meta = rs.getMetaData();
      for (int i=1; i<=meta.getColumnCount(); i++) {
        Object value = rs.getObject(i);
        if (value instanceof java.sql.Timestamp t) value = t.toInstant().toString();
        row.put(meta.getColumnLabel(i).toLowerCase(Locale.ROOT), value);
      }
      return row;
    }, id);
  }
  private List<Map<String,Object>> reservationEvents(String id) {
    return rows("select o.event_id,o.event_type,o.status,o.attempts,o.occurred_at,o.sent_at,i.consumed_at,f.attempts consumer_attempts from outbox_events o left join outbox_inbox i on i.event_id=o.event_id left join outbox_consumer_failures f on f.event_id=o.event_id where o.aggregate_id=? and o.event_type='seckill.reservation.created' order by o.occurred_at,o.event_id",id);
  }
  private Map<String,Object> anomalies(Map<String,Object> filters, int pageSize, String cursor) {
    if (!(filters.get("kind") instanceof String kind) || !Set.of("gift","recharge","seckill").contains(kind) || pageSize < 1 || (cursor != null && !cursor.isEmpty())) throw new IllegalArgumentException("Invalid anomaly filters");
    pageSize = Math.min(pageSize, 20);
    java.time.Instant from, to;
    try {
      String a=(String)filters.get("from"), b=(String)filters.get("to");
      if (!a.endsWith("Z") || !b.endsWith("Z")) throw new IllegalArgumentException();
      from=java.time.Instant.parse(a); to=java.time.Instant.parse(b);
      if (!to.isAfter(from) || java.time.Duration.between(from,to).compareTo(java.time.Duration.ofDays(31))>0) throw new IllegalArgumentException();
    } catch (RuntimeException ex) { throw new IllegalArgumentException("Invalid UTC window",ex); }
    String sql = switch(kind) {
      case "gift" -> "select g.id from gift_orders g where g.created_at>=? and g.created_at<? and not exists(select 1 from anchor_income a where a.order_id=g.id) order by g.created_at,g.id limit 21";
      case "recharge" -> "select o.id from recharge_orders o where o.created_at>=? and o.created_at<? and o.status='PAID' and not exists(select 1 from wallet_ledger l where l.business_id=o.id and l.entry_type='RECHARGE') order by o.created_at,o.id limit 21";
      default -> "select o.id from seckill_orders o where o.created_at>=? and o.created_at<? and ((o.status='PAID' and not exists(select 1 from seckill_entitlements e where e.order_id=o.id)) or (o.status='PENDING_PAYMENT' and o.pay_by<CURRENT_TIMESTAMP)) order by o.created_at,o.id limit 21";
    };
    var ids=db.queryForList(sql,String.class,java.sql.Timestamp.from(from),java.sql.Timestamp.from(to));
    boolean complete=ids.size()<=pageSize;
    var selected=ids.subList(0,Math.min(ids.size(),pageSize));
    List<Map<String,Object>> items=new ArrayList<>();
    if (!selected.isEmpty()) {
      Map<String,Object> result=query(Map.of("kind",kind,"orderIds",selected),pageSize,null);
      @SuppressWarnings("unchecked") var rows=(List<Map<String,Object>>)result.get("items");
      items.addAll(rows); complete &= Boolean.TRUE.equals(result.get("complete"));
    }
    if (kind.equals("seckill")) {
      var reservations=db.query("select id,state,reserved_at,reserve_by from campaign_reservations where reserved_at>=? and reserved_at<? and order_id is null and state='RESERVED' and reserve_by<CURRENT_TIMESTAMP order by reserved_at,id limit 21", (rs,n) -> {
        Map<String,Object> row=new LinkedHashMap<>(); row.put("reservation_id",rs.getString(1)); row.put("state",rs.getString(2)); row.put("reserved_at",rs.getTimestamp(3).toInstant().toString()); row.put("reserve_by",rs.getTimestamp(4).toInstant().toString()); return row;
      }, java.sql.Timestamp.from(from),java.sql.Timestamp.from(to));
      if (reservations.size()>pageSize-items.size()) complete=false;
      for (var reservation: reservations.subList(0,Math.min(reservations.size(),pageSize-items.size()))) {
        Map<String,Object> item=new LinkedHashMap<>(); item.put("kind",kind); item.put("reservation_only",true); item.put("reservation",List.of(reservation)); item.put("order",List.of());
        var events=reservationEvents((String)reservation.get("reservation_id"));
        boolean rowComplete=events.size()<=100;
        item.put("reservation_outbox",new ArrayList<>(events.subList(0,Math.min(100,events.size()))));
        item.put("complete",rowComplete); complete &= rowComplete; items.add(item);
      }
    }
    return Map.of("items",items,"complete",complete);
  }
  @org.springframework.transaction.annotation.Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  public Map<String,Object> query(Map<String,Object> filters, int pageSize, String cursor) {
    if (filters != null && filters.keySet().equals(Set.of("kind", "from", "to"))) return anomalies(filters, pageSize, cursor);
    if (filters == null || !(filters.get("kind") instanceof String kind) || !Set.of("gift","recharge","seckill").contains(kind)
        || !(filters.keySet().equals(Set.of("kind","orderId")) || filters.keySet().equals(Set.of("kind","orderIds")))
        || pageSize < 1 || (cursor != null && !cursor.isEmpty())) throw new IllegalArgumentException("Invalid order filters");
    Object raw = filters.containsKey("orderId") ? List.of(filters.get("orderId")) : filters.get("orderIds");
    if (!(raw instanceof List<?> ids) || ids.isEmpty() || ids.size()>20 || ids.size()>pageSize) throw new IllegalArgumentException("Expected 1 to 20 order IDs within page size");
    Set<String> unique = new LinkedHashSet<>();
    for (Object id : ids) if (!(id instanceof String s) || !s.matches("[A-Za-z0-9_-]{1,36}") || !unique.add(s)) throw new IllegalArgumentException("Invalid order ID");
    boolean complete = true;
    List<Map<String,Object>> items = new ArrayList<>();
    for (String id : unique) {
      Map<String,Object> item = new LinkedHashMap<>(); item.put("kind",kind); item.put("order_id",id);
      String cols = switch(kind) { case "gift" -> "id,total_coins,created_at"; case "recharge" -> "id,status,payable_fen,credited_coins,created_at,pay_by"; default -> "id,status,amount_fen,currency,created_at,pay_by,ends_at,review_status"; };
      item.put("order",rows("select " + cols + " from " + kind + "_orders where id=?",id));
      item.put("payments",kind.equals("gift") ? List.of() : rows("select amount_fen,currency,result,outcome,created_at from payment_notifications where order_id=? order by created_at,notification_id",id));
      item.put("ledger",kind.equals("seckill") ? List.of() : rows("select entry_type,delta_coins,created_at from wallet_ledger where business_id=? order by created_at,id",id));
      item.put("reservation",kind.equals("seckill") ? rows("select id as reservation_id,state,reserved_at,reserve_by from campaign_reservations where order_id=?",id) : List.of());
      @SuppressWarnings("unchecked") var reservations = (List<Map<String,Object>>)item.get("reservation");
      item.put("reservation_outbox",reservations.isEmpty() ? List.of() : reservationEvents((String)reservations.get(0).get("reservation_id")));
      item.put("entitlement",kind.equals("seckill") ? rows("select created_at from seckill_entitlements where order_id=?",id) : List.of());
      item.put("income",kind.equals("gift") ? rows("select amount_coins,created_at from anchor_income where order_id=?",id) : List.of());
      item.put("refunds",kind.equals("gift") ? rows("select status,amount_coins,updated_at from gift_refunds where order_id=?",id) : kind.equals("seckill") ? rows("select amount_fen,currency,status,created_at,confirmed_at from seckill_refunds where order_id=? order by created_at,id",id) : List.of());
      item.put("reversals",kind.equals("gift") ? rows("select amount_coins,created_at from anchor_income_reversals where order_id=?",id) : List.of());
      item.put("outbox",rows("select o.event_id,o.event_type,o.status,o.attempts,o.occurred_at,o.sent_at,i.consumed_at,f.attempts consumer_attempts from outbox_events o left join outbox_inbox i on i.event_id=o.event_id left join outbox_consumer_failures f on f.event_id=o.event_id where o.aggregate_id=? order by o.occurred_at,o.event_id",id));
      boolean itemComplete=true;
      for (var entry : item.entrySet()) if (entry.getValue() instanceof List<?> list && list.size()>100) {
        entry.setValue(new ArrayList<>(list.subList(0,100))); itemComplete=false; complete=false;
      }
      item.put("complete",itemComplete);
      items.add(item);
    }
    return Map.of("items",items,"complete",complete);
  }
}
