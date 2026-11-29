package com.yesbee.nwtrack.production;

import com.yesbee.nwtrack.shared.BusinessRuleException;
import com.yesbee.nwtrack.workflow.TrolleyAssignmentService;
import com.yesbee.nwtrack.notification.CancellationNoticeService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class LotCancellationService {
    private final JdbcTemplate jdbc;
    private final TrolleyAssignmentService trolleys;
    private final CancellationNoticeService notices;

    public LotCancellationService(JdbcTemplate jdbc, TrolleyAssignmentService trolleys, CancellationNoticeService notices) {
        this.jdbc = jdbc;
        this.trolleys = trolleys;
        this.notices = notices;
    }

    @Transactional
    public void cancel(UUID lotId, String reason, UUID actorId) {
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw new IllegalArgumentException("Cancellation requires a reason of at most 500 characters");
        }
        String status = jdbc.queryForObject("select status from lots where id=? for update", String.class, lotId);
        if ("COMPLETED".equals(status)) {
            throw new BusinessRuleException("COMPLETED_LOT_IMMUTABLE", "A completed Lot cannot be cancelled");
        }
        if ("CANCELLED".equals(status)) return;

        jdbc.queryForList("""
                select pe.id from process_executions pe join station_visits sv on sv.id=pe.station_visit_id
                where sv.lot_id=? order by pe.id for update of pe
                """, lotId);
        var machines = jdbc.queryForList("""
                select m.id from machines m where exists(
                 select 1 from process_machine_usage pmu join process_executions pe on pe.id=pmu.process_execution_id
                 join station_visits sv on sv.id=pe.station_visit_id
                 where sv.lot_id=? and pmu.machine_id=m.id and pmu.completed_at is null)
                order by m.id for update
                """, UUID.class, lotId);
        jdbc.update("""
                update process_machine_usage pmu set completed_at=now(),completed_by=?,reason=?
                from process_executions pe join station_visits sv on sv.id=pe.station_visit_id
                where pmu.process_execution_id=pe.id and sv.lot_id=? and pmu.completed_at is null
                """, actorId, reason, lotId);
        for (UUID machine : machines) {
            jdbc.update("""
                    update machines set status=case when not active then 'INACTIVE'
                     when status in ('DOWN','MAINTENANCE') then status else 'AVAILABLE' end,version=version+1
                    where id=? and not exists(select 1 from process_machine_usage where machine_id=? and completed_at is null)
                    """, machine, machine);
        }
        trolleys.releaseActive(lotId, actorId);
        jdbc.update("""
                update storage_occupancies set retrieved_at=now(),retrieved_by=?
                where lot_id=? and retrieved_at is null
                """, actorId, lotId);
        jdbc.update("""
                insert into process_state_events(process_execution_id,from_status,to_status,actor_id,reason)
                select pe.id,pe.status,'CANCELLED',?,? from process_executions pe
                join station_visits sv on sv.id=pe.station_visit_id
                where sv.lot_id=? and pe.status not in ('COMPLETED','SKIPPED','CANCELLED')
                """, actorId, reason, lotId);
        jdbc.update("""
                update process_executions pe set status='CANCELLED',cancelled_at=now(),reason=?,version=pe.version+1
                from station_visits sv where pe.station_visit_id=sv.id and sv.lot_id=?
                 and pe.status not in ('COMPLETED','SKIPPED','CANCELLED')
                """, reason, lotId);
        jdbc.update("""
                update station_visits set status='CANCELLED',version=version+1
                where lot_id=? and status not in ('COMPLETED','CANCELLED')
                """, lotId);
        jdbc.update("update lot_route_entries set status='CANCELLED' where lot_id=? and status<>'COMPLETED'", lotId);
        jdbc.update("""
                update lots set status='CANCELLED',current_location_type='CANCELLED',current_location_id=null,
                 cancelled_at=now(),cancellation_reason=?,version=version+1 where id=?
                """, reason, lotId);
        jdbc.update("""
                update notification_deliveries set discarded_at=now() where lot_id=? and delivered_at is null
                 and discarded_at is null
                """, lotId);
        jdbc.update("insert into lot_location_events(lot_id,location_type,actor_id,detail) values (?,'CANCELLED',?,jsonb_build_object('reason',?::text))", lotId, actorId, reason);
        jdbc.update("insert into audit_log(actor_id,action,object_type,object_id,outcome,reason) values (?,'CANCEL','LOT',?,'SUCCESS',?)", actorId, lotId, reason);
        notices.queue(lotId, actorId);
    }
}
