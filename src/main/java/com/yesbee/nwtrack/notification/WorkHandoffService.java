package com.yesbee.nwtrack.notification;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@Transactional(propagation = Propagation.MANDATORY)
public class WorkHandoffService {
    private final JdbcTemplate jdbc;

    public WorkHandoffService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void afterResolved(UUID executionId) {
        jdbc.update("""
                insert into outbox_events(id,aggregate_type,aggregate_id,aggregate_version,event_type,payload)
                select gen_random_uuid(),'LOT',l.id,l.version,'WORK_READY',jsonb_build_object(
                 'lotId',l.id,'lotNumber',l.lot_number,'destinationStationId',next.station_id,
                 'visitId',next.visit_id,'executionId',next.execution_id,'processId',next.process_id,
                 'routeSequence',next.route_sequence,'executionVersion',next.version,
                 'readyForHandoff',next.route_sequence>l.current_route_sequence)
                from process_executions source join station_visits source_visit on source_visit.id=source.station_visit_id
                join lots l on l.id=source_visit.lot_id
                cross join lateral (
                 select pe.id execution_id,pe.process_id,pe.status,pe.version,sv.id visit_id,sv.station_id,
                  lr.sequence_no route_sequence
                 from station_visits sv join lot_route_entries lr on lr.id=sv.lot_route_entry_id
                 join process_executions pe on pe.station_visit_id=sv.id
                 where sv.lot_id=l.id and pe.status not in ('COMPLETED','SKIPPED','CANCELLED')
                 order by lr.sequence_no,pe.sequence_no,pe.id limit 1
                ) next
                where source.id=? and next.status='PENDING' and l.status not in ('COMPLETED','CANCELLED')
                on conflict do nothing
                """, executionId);
    }
}
