package com.yesbee.nwtrack.notification;

import com.yesbee.nwtrack.shared.BusinessRuleException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Objects;

@Service
public class NotificationRetryWorker {
    private static final Logger LOG = LoggerFactory.getLogger(NotificationRetryWorker.class);
    public enum Queue {
        OUTBOX("outbox_events", "published_at is null and failed_at is null"),
        DELIVERY("notification_deliveries", "delivered_at is null and discarded_at is null and failed_at is null");

        private final String table;
        private final String pending;
        Queue(String table, String pending) { this.table = table; this.pending = pending; }
    }

    private final JdbcTemplate jdbc;
    private final NotificationService notifications;
    private final NotificationRetryPolicy retry;
    private final TransactionTemplate transaction;

    public NotificationRetryWorker(JdbcTemplate jdbc, NotificationService notifications,
            NotificationRetryPolicy retry, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.notifications = notifications;
        this.retry = retry;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public List<UUID> due(Queue queue) {
        return jdbc.queryForList("select id from " + queue.table + " where " + queue.pending
                + " and next_attempt_at<=now() order by created_at,id limit 50", UUID.class);
    }

    public boolean attempt(Queue queue, UUID id) {
        try {
            return Boolean.TRUE.equals(transaction.execute(status -> {
                // Delivery and cancellation both lock the lot before the delivery row.
                if (queue == Queue.DELIVERY) {
                    var lots = jdbc.queryForList("select lot_id from notification_deliveries where id=?", UUID.class, id);
                    if (!lots.isEmpty() && lots.getFirst() != null) lockLot(lots.getFirst());
                }
                var rows = jdbc.queryForList("select * from " + queue.table + " where id=? and " + queue.pending
                        + " and next_attempt_at<=now() for update skip locked", id);
                if (rows.isEmpty()) return false;
                Map<String, Object> row = rows.getFirst();
                Map<String, Object> payload = notifications.readPayload(row.get("payload").toString());
                if (queue == Queue.OUTBOX) {
                    UUID lot = NotificationService.uuid(payload, "lotId");
                    if (lot != null) lockLot(lot);
                    notifications.prepare(id, row.get("event_type").toString(), payload);
                    jdbc.update("update outbox_events set published_at=now(),last_error=null where id=?", id);
                } else {
                    UUID user = (UUID) row.get("recipient_user_id");
                    var body = notifications.deliveryPayload(user, row.get("event_type").toString(), payload);
                    if (body.isEmpty() || user == null && !Objects.equals(row.get("station_id"),
                            NotificationService.uuid(body.get(), "destinationStationId"))) {
                        jdbc.update("update notification_deliveries set discarded_at=now() where id=?", id);
                    } else {
                        // The preparation transaction is already committed. Each transport attempt is isolated.
                        notifications.send(user, (UUID) row.get("station_id"), body.get());
                        jdbc.update("update notification_deliveries set delivered_at=now(),last_error=null where id=?", id);
                        if (user != null) jdbc.update("""
                                update notifications set delivered_at=now() where source_event_id=? and recipient_user_id=?
                                """, row.get("source_event_id"), user);
                    }
                }
                return true;
            }));
        } catch (RuntimeException ex) {
            recordFailure(queue, id, ex);
            return false;
        }
    }

    private void lockLot(UUID lot) {
        jdbc.queryForObject("select id from lots where id=? for update", UUID.class, lot);
    }

    private void recordFailure(Queue queue, UUID id, RuntimeException failure) {
        String detail = failure.getClass().getSimpleName() + ": " + String.valueOf(failure.getMessage());
        String error = detail.substring(0, Math.min(detail.length(), 2000));
        transaction.executeWithoutResult(status -> {
            var attempts = jdbc.queryForList("select attempt_count from " + queue.table + " where id=? and "
                    + queue.pending + " for update", Integer.class, id);
            if (attempts.isEmpty()) return;
            int attempt = attempts.getFirst() + 1;
            jdbc.update("update " + queue.table + " set attempt_count=?,last_error=?,"
                    + "next_attempt_at=now()+(? * interval '1 millisecond'),"
                    + "failed_at=case when ?>=? then now() else null end where id=?",
                    attempt, error, retry.delay(attempt).toMillis(), attempt, retry.maxAttempts(), id);
            jdbc.update("""
                    insert into audit_log(action,object_type,object_id,outcome,reason,detail)
                    values ('NOTIFICATION_ATTEMPT',?,?,'FAILED',?,jsonb_build_object('attempt',?::integer))
                    """, queue.name(), id, error.substring(0, Math.min(error.length(), 500)), attempt);
        });
        LOG.warn("Notification attempt failed: queue={}, id={}, error={}", queue, id, error);
    }

    public void requeue(Queue queue, UUID id, UUID actor, String reason) {
        transaction.executeWithoutResult(status -> {
            int changed = jdbc.update("update " + queue.table
                    + " set failed_at=null,attempt_count=0,last_error=null,next_attempt_at=now()"
                    + " where id=? and failed_at is not null", id);
            if (changed != 1) throw new BusinessRuleException("NOTIFICATION_NOT_FAILED", "Only failed items can be retried");
            jdbc.update("""
                    insert into audit_log(actor_id,action,object_type,object_id,outcome,reason)
                    values (?,'NOTIFICATION_REQUEUE',?,?,'SUCCESS',?)
                    """, actor, queue.name(), id, reason);
        });
    }
}
