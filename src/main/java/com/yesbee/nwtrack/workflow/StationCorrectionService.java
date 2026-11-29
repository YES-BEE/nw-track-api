package com.yesbee.nwtrack.workflow;

import com.yesbee.nwtrack.notification.NotificationService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

@Service
public class StationCorrectionService {
    private final JdbcTemplate jdbc;
    private final StationAccessService access;
    private final NotificationService notifications;

    public StationCorrectionService(JdbcTemplate jdbc, StationAccessService access, NotificationService notifications) {
        this.jdbc = jdbc;
        this.access = access;
        this.notifications = notifications;
    }

    @Transactional
    public Map<String, Object> correct(UUID visitId, UUID actualStationId, String reason, UUID actorId) {
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw new IllegalArgumentException("Station correction requires a reason of at most 500 characters");
        }
        UUID lotId = jdbc.queryForObject("select lot_id from station_visits where id=?", UUID.class, visitId);
        jdbc.queryForObject("select id from lots where id=? for update", UUID.class, lotId);
        UUID previous = jdbc.queryForObject("select station_id from station_visits where id=? for update", UUID.class, visitId);
        access.assertCanOperate(actorId, actualStationId);
        if (previous.equals(actualStationId)) return visit(visitId);

        jdbc.update("update station_visits set station_id=?,version=version+1 where id=?", actualStationId, visitId);
        jdbc.update("""
                update notification_deliveries set discarded_at=now()
                where visit_id=? and delivered_at is null and discarded_at is null
                """, visitId);
        // V14 produces a fresh status update when the lot has a dispatch history.
        jdbc.update("update lots set version=version+1 where id=?", lotId);
        notifications.target("LOT_UPDATED", Map.of("lotId", lotId))
                .filter(target -> target.visitId().equals(visitId))
                .ifPresent(target -> {
                    boolean incoming = "DISPATCHED".equals(target.lotStatus())
                            && target.routeSequence() == target.currentRouteSequence();
                    if (incoming) {
                        queue(target, "INCOMING_LOT");
                    } else if (!jdbc.queryForObject("""
                            select exists(select 1 from outbox_events where aggregate_id=? and event_type='INCOMING_LOT')
                            """, Boolean.class, lotId)) {
                        queue(target, "LOT_UPDATED");
                    }
                });
        jdbc.update("""
                insert into audit_log(actor_id,action,object_type,object_id,outcome,reason,detail)
                values (?,'WRONG_STATION_OVERRIDE','STATION_VISIT',?,'SUCCESS',?,
                 jsonb_build_object('expectedStationId',?::uuid,'actualStationId',?::uuid))
                """, actorId, visitId, reason, previous, actualStationId);
        return visit(visitId);
    }

    private void queue(NotificationService.Target target, String eventType) {
        jdbc.update("""
                insert into outbox_events(id,aggregate_type,aggregate_id,aggregate_version,event_type,payload)
                select gen_random_uuid(),'LOT',l.id,l.version,?,jsonb_build_object(
                 'lotId',l.id,'lotNumber',l.lot_number,'destinationStationId',?::uuid,
                 'visitId',?::uuid,'executionId',?::uuid,'currentProcessExecutionId',?::uuid,
                 'processId',?::uuid,'executionVersion',?::bigint)
                from lots l where l.id=?
                """, eventType, target.stationId(), target.visitId(), target.executionId(), target.executionId(),
                target.processId(), target.executionVersion(), target.lotId());
    }

    private Map<String, Object> visit(UUID id) {
        return jdbc.queryForMap("select id,lot_id,station_id,status,version from station_visits where id=?", id);
    }
}
