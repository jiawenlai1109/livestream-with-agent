package cn.livestream;

import cn.livestream.outbox.*;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Service
class SeckillService {
  final State state;
  final JdbcTemplate db;
  final TransactionTemplate tx;
  final CampaignReservationGateway reservations;
  final TradeCouponGateway clock;
  final OutboxWriter outbox;
  final ObjectMapper json = new ObjectMapper();

  SeckillService(
      State state,
      TransactionTemplate tx,
      CampaignReservationGateway reservations,
      TradeCouponGateway clock,
      OutboxWriter outbox) {
    this.state = state;
    this.db = state.db;
    this.tx = tx;
    this.reservations = reservations;
    this.clock = clock;
    this.outbox = outbox;
  }

  Instant now() {
    return clock.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
  }

  Timestamp ts(Instant value) {
    return Timestamp.from(value);
  }

  Instant instant(Object value) {
    return ((Timestamp) value).toInstant();
  }

  Instant min(Instant a, Instant b) {
    return a.isBefore(b) ? a : b;
  }

  Map<String, Object> row(String id, boolean lock) {
    var rows =
        db.queryForList(
            "select * from seckill_orders where id=?" + (lock ? " for update" : ""), id);
    return rows.isEmpty() ? null : rows.get(0);
  }

  boolean ownsOrder(String id) {
    return row(id, false) != null;
  }

  Map<String, Object> owned(String id, String user) {
    var r = row(id, false);
    if (r == null || !user.equals(r.get("user_id"))) throw new ApiError(404, "NOT_FOUND");
    return r;
  }

  Map<String, Object> view(Map<String, Object> r) {
    var result = new LinkedHashMap<String, Object>();
    result.put("orderId", r.get("id"));
    result.put("campaignId", r.get("campaign_id"));
    result.put("reservationId", r.get("reservation_id"));
    result.put("amountFen", r.get("amount_fen"));
    result.put("currency", r.get("currency"));
    result.put("status", r.get("status"));
    result.put("createdAt", instant(r.get("created_at")).toString());
    result.put("payBy", instant(r.get("pay_by")).toString());
    result.put("serverTime", now().toString());
    var ent = db.queryForList("select id from seckill_entitlements where order_id=?", r.get("id"));
    result.put("entitlementId", ent.isEmpty() ? null : ent.get(0).get("id"));
    var refunds =
        db.queryForList("select status from seckill_refunds where order_id=?", r.get("id"));
    result.put(
        "refundStatus",
        refunds.isEmpty()
            ? null
            : refunds.stream().anyMatch(x -> !"REFUNDED".equals(x.get("status")))
                ? "PENDING"
                : "REFUNDED");
    return result;
  }

  void createOrder(String reservationId) {
    // Called inside the inbox transaction; a late or replayed event must not revive a reservation.
    var res = reservations.lock(reservationId);
    if (res == null || !"RESERVED".equals(res.state())) return;
    Instant now = now();
    if (!now.isBefore(res.reserveBy()) || !now.isBefore(res.endsAt())) {
      if (!reservations.release(reservationId))
        throw new IllegalStateException("Reservation release failed");
      return;
    }
    String id = state.id();
    db.update(
        "insert into"
            + " seckill_orders(id,reservation_id,campaign_id,user_id,amount_fen,currency,entitlement_name,status,created_at,pay_by,ends_at)"
            + " values (?,?,?,?,?,?,?,'PENDING_PAYMENT',?,?,?)",
        id,
        reservationId,
        res.campaignId(),
        res.userId(),
        res.amountFen(),
        res.currency(),
        res.entitlementName(),
        ts(now),
        ts(min(now.plusSeconds(900), res.endsAt())),
        ts(res.endsAt()));
    if (!reservations.markOrdered(reservationId, id))
      throw new IllegalStateException("Reservation order transition failed");
  }

  void emitEntitlement(Map<String, Object> r, Instant at) {
    var payload =
        Map.of(
            "orderId",
            r.get("id"),
            "campaignId",
            r.get("campaign_id"),
            "reservationId",
            r.get("reservation_id"),
            "userId",
            r.get("user_id"),
            "entitlementName",
            r.get("entitlement_name"));
    outbox.append(
        new OutboxEvent(
            state.id(),
            "seckill.entitlement.requested",
            1,
            (String) r.get("id"),
            at,
            json.writeValueAsString(payload)));
  }

  void grant(String orderId) {
    var r = row(orderId, true);
    if (r == null || !"PAID".equals(r.get("status")))
      throw new IllegalStateException("Order not paid");
    if (db.queryForList("select id from seckill_entitlements where order_id=?", orderId).isEmpty())
      db.update(
          "insert into seckill_entitlements values (?,?,?,?,?,?)",
          state.id(),
          orderId,
          r.get("campaign_id"),
          r.get("user_id"),
          r.get("entitlement_name"),
          ts(now()));
  }

  TradeService.Outcome payment(TradeService.Payment p) {
    return payment(p, false);
  }

  TradeService.Outcome payment(TradeService.Payment p, boolean simulatedRequest) {
    for (int i = 0; ; i++) {
      try {
        return paymentAttempt(p, simulatedRequest);
      } catch (org.springframework.dao.DuplicateKeyException
          | org.springframework.dao.ConcurrencyFailureException e) {
        if (i >= 4) throw e;
      }
    }
  }

  TradeService.Outcome paymentAttempt(TradeService.Payment p, boolean simulatedRequest) {
    return tx.execute(
        status -> {
          String notification = TradeService.keyHash(p.notificationId()),
              provider = TradeService.keyHash(p.providerPaymentId());
          var previous =
              db.queryForList(
                  "select * from payment_notifications where notification_id=?", notification);
          if (!previous.isEmpty()) {
            var n = previous.get(0);
            if (!provider.equals(n.get("provider_payment_id"))
                || !p.orderId().equals(n.get("order_id"))
                || p.amountFen() != ((Number) n.get("amount_fen")).longValue()
                || !p.currency().equals(n.get("currency"))
                || !p.result().equals(n.get("result")))
              return new TradeService.Outcome(409, "PAYMENT_CONFLICT", null, null);
            String outcome = (String) n.get("outcome");
            if (!"OK".equals(outcome)) return new TradeService.Outcome(409, outcome, null, null);
            var current = row(p.orderId(), false);
            return new TradeService.Outcome(200, null, p.orderId(), (String) current.get("status"));
          }
          var initial = row(p.orderId(), false);
          if (initial == null) return new TradeService.Outcome(404, "NOT_FOUND", null, null);
          var reservation = reservations.lock((String) initial.get("reservation_id"));
          if (reservation == null) throw new IllegalStateException("Missing reservation");
          var r = row(p.orderId(), true);
          if (simulatedRequest
              && !"PAID".equals(r.get("status"))
              && (!"PENDING_PAYMENT".equals(r.get("status"))
                  || !now().isBefore(instant(r.get("pay_by")))
                  || !now().isBefore(instant(r.get("ends_at")))))
            return new TradeService.Outcome(409, "PAYMENT_EXPIRED", null, null);
          var providers =
              db.queryForList(
                  "select order_id from payment_provider_ids where provider_payment_id=?",
                  provider);
          String outcome =
              !providers.isEmpty() && !p.orderId().equals(providers.get(0).get("order_id"))
                  ? "PAYMENT_CONFLICT"
                  : p.amountFen() != ((Number) r.get("amount_fen")).longValue()
                          || !p.currency().equals(r.get("currency"))
                      ? "PAYMENT_MISMATCH"
                      : "OK";
          if ("OK".equals(outcome)) {
            if (providers.isEmpty())
              db.update("insert into payment_provider_ids values (?,?)", provider, p.orderId());
            Instant now = now();
            String orderStatus = (String) r.get("status");
            if ("SUCCEEDED".equals(p.result())) {
              if ("PENDING_PAYMENT".equals(orderStatus)
                  && now.isBefore(instant(r.get("pay_by")))
                  && now.isBefore(instant(r.get("ends_at")))) {
                if (!reservations.consume(reservation.reservationId()))
                  throw new IllegalStateException("Reservation consume failed");
                db.update(
                    "update seckill_orders set status='PAID',review_status=null where id=?",
                    p.orderId());
                emitEntitlement(r, now);
                orderStatus = "PAID";
              } else if (!"PAID".equals(orderStatus)) {
                if ("PENDING_PAYMENT".equals(orderStatus)) {
                  closeLocked(r, reservation);
                  orderStatus = "CLOSED";
                }
                if (db.queryForList(
                        "select id from seckill_refunds where provider_payment_id=?", provider)
                    .isEmpty())
                  db.update(
                      "insert into seckill_refunds values (?,?,?,?,?,'PENDING',?,null)",
                      state.id(),
                      p.orderId(),
                      provider,
                      p.amountFen(),
                      p.currency(),
                      ts(now));
              } else {
                // A distinct successful provider transaction after payment represents an extra
                // charge.
                var paid =
                    db.queryForList(
                        "select provider_payment_id from payment_notifications where order_id=? and"
                            + " result='SUCCEEDED' and outcome='OK'",
                        p.orderId());
                if (!paid.isEmpty()
                    && paid.stream().noneMatch(x -> provider.equals(x.get("provider_payment_id")))
                    && db.queryForList(
                            "select id from seckill_refunds where provider_payment_id=?", provider)
                        .isEmpty())
                  db.update(
                      "insert into seckill_refunds values (?,?,?,?,?,'PENDING',?,null)",
                      state.id(),
                      p.orderId(),
                      provider,
                      p.amountFen(),
                      p.currency(),
                      ts(now));
              }
            }
          }
          db.update(
              "insert into payment_notifications values (?,?,?,?,?,?,?,?)",
              notification,
              provider,
              p.orderId(),
              p.amountFen(),
              p.currency(),
              p.result(),
              outcome,
              ts(now()));
          if (!"OK".equals(outcome)) return new TradeService.Outcome(409, outcome, null, null);
          return new TradeService.Outcome(
              200, null, p.orderId(), (String) row(p.orderId(), false).get("status"));
        });
  }

  void closeLocked(Map<String, Object> r, CampaignReservationGateway.Reservation reservation) {
    if (!"PENDING_PAYMENT".equals(r.get("status"))) return;
    if (!reservations.release(reservation.reservationId()))
      throw new IllegalStateException("Reservation release failed");
    db.update("update seckill_orders set status='CLOSED' where id=?", r.get("id"));
  }

  void closeExpired(String id) {
    tx.executeWithoutResult(
        status -> {
          var initial = row(id, false);
          if (initial == null) return;
          var res = reservations.lock((String) initial.get("reservation_id"));
          if (res == null) throw new IllegalStateException("Missing reservation");
          var r = row(id, true);
          Instant now = now();
          if (!"PENDING_PAYMENT".equals(r.get("status")) || now.isBefore(instant(r.get("pay_by"))))
            return;
          var channel =
              db.queryForList(
                  "select result,provider_payment_id from seckill_channel_results where order_id=?",
                  id);
          String result = channel.isEmpty() ? "NOT_PAID" : (String) channel.get(0).get("result");
          if (!channel.isEmpty())
            db.update(
                "update seckill_channel_results set checked_at=? where order_id=?", ts(now), id);
          boolean waiting =
              "UNKNOWN".equals(result)
                  && now.isBefore(
                      min(instant(r.get("pay_by")).plusSeconds(300), instant(r.get("ends_at"))));
          String review = "UNKNOWN".equals(result) && !waiting ? "NEEDS_MANUAL" : result;
          db.update(
              "update seckill_orders set review_status=?,reviewed_at=? where id=?",
              review,
              ts(now),
              id);
          if (waiting) return;
          if ("SUCCEEDED".equals(result)) {
            String provider = (String) channel.get(0).get("provider_payment_id");
            if (provider == null)
              throw new IllegalStateException("Channel success missing payment ID");
            var outcome =
                payment(
                    new TradeService.Payment(
                        "query-" + provider,
                        provider,
                        id,
                        ((Number) r.get("amount_fen")).longValue(),
                        (String) r.get("currency"),
                        "SUCCEEDED"));
            if (outcome.status() != 200)
              throw new IllegalStateException("Channel query conflict: " + outcome.code());
            return;
          }
          closeLocked(r, res);
        });
  }

  // Simulated channel test seam: UNKNOWN exercises the bounded review path.
  void channelResult(String id, String result, String providerPaymentId) {
    if (!Set.of("UNKNOWN", "NOT_PAID", "SUCCEEDED").contains(result)
        || ("SUCCEEDED".equals(result)
            && (providerPaymentId == null || providerPaymentId.isBlank())))
      throw new IllegalArgumentException("Invalid channel result");
    tx.executeWithoutResult(
        status -> {
          if (db.update(
                  "update seckill_channel_results set result=?,provider_payment_id=? where"
                      + " order_id=?",
                  result,
                  providerPaymentId,
                  id)
              == 0)
            db.update(
                "insert into seckill_channel_results(order_id,result,provider_payment_id) values"
                    + " (?,?,?)",
                id,
                result,
                providerPaymentId);
        });
  }

  // Submission and channel confirmation are distinct durable states. The refund ID is
  // the simulated channel idempotency key, so a crash after submission is safe to retry.
  void processRefund(String refundId) {
    tx.executeWithoutResult(
        status -> {
          var rows =
              db.queryForList("select * from seckill_refunds where id=? for update", refundId);
          if (rows.isEmpty() || "REFUNDED".equals(rows.get(0).get("status"))) return;
          var refund = rows.get(0);
          var channel =
              db.queryForList("select * from seckill_channel_refunds where refund_id=?", refundId);
          if (channel.isEmpty()) {
            db.update(
                "insert into seckill_channel_refunds values (?,?,?, ?,null)",
                refundId,
                refund.get("order_id"),
                "ACCEPTED",
                ts(now()));
            db.update("update seckill_refunds set status='SUBMITTED' where id=?", refundId);
            return;
          }
          if ("ACCEPTED".equals(channel.get(0).get("status"))) {
            db.update(
                "update seckill_channel_refunds set status='CONFIRMED',confirmed_at=? where"
                    + " refund_id=?",
                ts(now()),
                refundId);
          }
          // A fresh query models querying the channel, rather than treating acceptance as success.
          String confirmed =
              db.queryForObject(
                  "select status from seckill_channel_refunds where refund_id=?",
                  String.class,
                  refundId);
          if ("CONFIRMED".equals(confirmed))
            db.update(
                "update seckill_refunds set status='REFUNDED',confirmed_at=? where id=?",
                ts(now()),
                refundId);
        });
  }

  @Scheduled(fixedDelayString = "${ls.seckill.refund-scan-ms:60000}")
  void scanRefunds() {
    var ids =
        db.queryForList(
            "select id from seckill_refunds where status<>'REFUNDED' order by created_at limit 100",
            String.class);
    for (String id : ids) {
      try {
        processRefund(id);
      } catch (RuntimeException e) {
        org.slf4j.LoggerFactory.getLogger(SeckillService.class)
            .warn("Refund processing failed for {}", id, e);
      }
    }
  }

  @Scheduled(fixedDelayString = "${ls.seckill.expiry-scan-ms:60000}")
  void scan() {
    var ids =
        db.queryForList(
            "select id from seckill_orders where status='PENDING_PAYMENT' and pay_by<=? order by"
                + " pay_by limit 100",
            String.class,
            ts(now()));
    for (String id : ids) {
      try {
        closeExpired(id);
      } catch (RuntimeException e) {
        org.slf4j.LoggerFactory.getLogger(SeckillService.class)
            .warn("Order expiry failed for {}", id, e);
      }
    }
  }
}

@Component
class SeckillReservationHandler implements OutboxHandler {
  final SeckillService service;

  SeckillReservationHandler(SeckillService service) {
    this.service = service;
  }

  public String eventType() {
    return "seckill.reservation.created";
  }

  public void handle(OutboxEvent event) {
    service.createOrder(event.aggregateId());
  }
}

@Component
class SeckillEntitlementHandler implements OutboxHandler {
  final SeckillService service;

  SeckillEntitlementHandler(SeckillService service) {
    this.service = service;
  }

  public String eventType() {
    return "seckill.entitlement.requested";
  }

  public void handle(OutboxEvent event) {
    service.grant(event.aggregateId());
  }
}

@RestController
@RequestMapping("/api/v1")
class SeckillApi {
  final SeckillService service;
  final State state;

  @Value("${LS_SIM_PAYMENT_ENABLED:false}")
  boolean enabled;

  SeckillApi(SeckillService service, State state) {
    this.service = service;
    this.state = state;
  }

  @GetMapping("/seckill/orders/{id}")
  Object order(HttpServletRequest request, @PathVariable String id) {
    String user = state.require(request).userId();
    var order = service.owned(id, user);
    if ("PENDING_PAYMENT".equals(order.get("status"))
        && !service.now().isBefore(service.instant(order.get("pay_by")))) {
      service.closeExpired(id);
      order = service.owned(id, user);
    }
    return service.view(order);
  }

  @PostMapping("/seckill/orders/{id}/simulate-payment")
  Object simulate(
      HttpServletRequest request,
      @PathVariable String id,
      @RequestBody(required = false) Map<String, Object> body) {
    if (!enabled) throw new ApiError(404, "NOT_FOUND");
    String user = state.require(request).userId();
    if (body != null && !body.isEmpty()) throw new ApiError(400, "INVALID_REQUEST");
    var r = service.owned(id, user);
    if ("PAID".equals(r.get("status"))) return service.view(r);
    if ("CLOSED".equals(r.get("status"))) throw new ApiError(409, "PAYMENT_EXPIRED");
    if (!service.now().isBefore(service.instant(r.get("pay_by")))
        || !service.now().isBefore(service.instant(r.get("ends_at")))) {
      service.closeExpired(id);
      throw new ApiError(409, "PAYMENT_EXPIRED");
    }
    var result =
        service.payment(
            new TradeService.Payment(
                "seckill-demo-notification-" + id,
                "seckill-demo-payment-" + id,
                id,
                ((Number) r.get("amount_fen")).longValue(),
                (String) r.get("currency"),
                "SUCCEEDED"),
            true);
    if (result.status() != 200) throw new ApiError(result.status(), result.code());
    if (!"PAID".equals(result.orderStatus())) throw new ApiError(409, "PAYMENT_EXPIRED");
    return service.view(service.owned(id, user));
  }
}
