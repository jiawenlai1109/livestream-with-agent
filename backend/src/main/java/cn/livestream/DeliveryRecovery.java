package cn.livestream;

import static cn.livestream.TradeService.ts;
import static cn.livestream.outbox.OutboxConsumer.MAX_FAILURES;

import java.time.Instant;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class DeliveryRecovery {
  private static final Logger log = LoggerFactory.getLogger(DeliveryRecovery.class);
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final OperationsAudit audit;
  private final long graceSeconds;

  DeliveryRecovery(
      State state,
      TransactionTemplate tx,
      OperationsAudit audit,
      @Value("${ls.ops.delivery-grace-seconds:120}") long graceSeconds) {
    this.db = state.db;
    this.tx = tx;
    this.audit = audit;
    this.graceSeconds = Math.max(1, graceSeconds);
  }

  @Scheduled(fixedDelayString = "${ls.ops.recovery-scan-ms:30000}")
  void scan() {
    Instant now = Instant.now();
    for (String id :
        db.queryForList(
            "select o.event_id from outbox_events o left join outbox_inbox i on"
                + " i.event_id=o.event_id left join outbox_consumer_failures f on"
                + " f.event_id=o.event_id left join compensation_tasks c on c.event_id=o.event_id"
                + " where o.status='SENT' and o.sent_at<=? and i.event_id is null and f.event_id is"
                + " null and (c.event_id is null or (c.status='RETRY' and c.next_attempt_at<=?))"
                + " order by o.sent_at limit 50",
            String.class,
            ts(now.minusSeconds(graceSeconds)),
            ts(now))) {
      try {
        tx.executeWithoutResult(status -> recover(id, now));
      } catch (RuntimeException failure) {
        log.warn("Delivery compensation failed for event {}", id, failure);
      }
    }
    db.update(
        "update compensation_tasks set status='DONE',updated_at=? where status<>'DONE' and"
            + " exists(select 1 from outbox_inbox i where i.event_id=compensation_tasks.event_id)",
        ts(now));
  }

  private void recover(String id, Instant now) {
    var event = lockEvent(id);
    if (!"SENT".equals(event.get("status")) || inbox(id) || failures(id) > 0) return;
    var tasks = db.queryForList("select * from compensation_tasks where event_id=? for update", id);
    if (tasks.isEmpty()) {
      db.update(
          "insert into compensation_tasks values (?,'RETRY',1,?,?)",
          id,
          ts(now.plusSeconds(graceSeconds)),
          ts(now));
      enqueue(id, now);
      return;
    }
    var task = tasks.getFirst();
    if (!"RETRY".equals(task.get("status"))
        || ((java.sql.Timestamp) task.get("next_attempt_at")).toInstant().isAfter(now)) return;
    int count = ((Number) task.get("attempts")).intValue();
    if (count >= MAX_FAILURES) {
      db.update(
          "update compensation_tasks set status='MANUAL',updated_at=? where event_id=?",
          ts(now),
          id);
      log.error("Delivery compensation exhausted for event {}", id);
      return;
    }
    db.update(
        "update compensation_tasks set attempts=attempts+1,next_attempt_at=?,updated_at=? where"
            + " event_id=?",
        ts(now.plusSeconds(graceSeconds)),
        ts(now),
        id);
    enqueue(id, now);
  }

  Map<String, String> replay(String id, State.User actor, String reason) {
    return tx.execute(
        status -> {
          var event = lockEvent(id);
          boolean consumed = inbox(id);
          int failures = failures(id);
          String result;
          if (consumed && failures == 0) {
            result = "ALREADY_APPLIED";
          } else if ("PENDING".equals(event.get("status"))) {
            result = "ALREADY_QUEUED";
          } else {
            var manual =
                db.queryForList(
                    "select event_id from compensation_tasks where event_id=? and status='MANUAL'",
                    id);
            if (failures < MAX_FAILURES && !"DEAD".equals(event.get("status")) && manual.isEmpty())
              throw new ApiError(409, "EVENT_NOT_REPLAYABLE");
            db.update("delete from outbox_consumer_failures where event_id=?", id);
            db.update("delete from compensation_tasks where event_id=?", id);
            enqueue(id, Instant.now());
            result = "QUEUED";
          }
          audit.add(actor, "OUTBOX_REPLAY", id, reason, result);
          return Map.of("eventId", id, "result", result);
        });
  }

  private Map<String, Object> lockEvent(String id) {
    return db
        .queryForList("select status from outbox_events where event_id=? for update", id)
        .stream()
        .findFirst()
        .orElseThrow(() -> new ApiError(404, "NOT_FOUND"));
  }

  private boolean inbox(String id) {
    return !db.queryForList("select event_id from outbox_inbox where event_id=?", id).isEmpty();
  }

  private int failures(String id) {
    return db
        .queryForList(
            "select attempts from outbox_consumer_failures where event_id=?", Integer.class, id)
        .stream()
        .findFirst()
        .orElse(0);
  }

  private void enqueue(String id, Instant now) {
    db.update(
        "update outbox_events set status='PENDING',attempts=0,next_attempt_at=?,sent_at=NULL,"
            + " last_error=NULL,lease_token=NULL,lease_until=NULL where event_id=?",
        ts(now),
        id);
  }
}
