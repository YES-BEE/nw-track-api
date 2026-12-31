package com.yesbee.nwtrack.notification;

import java.util.UUID;

/** Current assigned work supplements notification history without generating historical deliveries. */
final class CurrentWorkFeed {
    private CurrentWorkFeed() {}

    static String source(UUID actor) {
        String user="'"+actor+"'::uuid";
        return """
            (select id,recipient_user_id,event_type,payload,created_at,delivered_at from notifications
             union all
             select sv.id,%s,'INCOMING_LOT',
               jsonb_build_object('lotId',work_l.id,'lotNumber',work_l.lot_number,
                 'styleId',s.id,'styleNumber',s.style_number,
                 'createdAt',floor(extract(epoch from work_l.created_at)*1000)::bigint),
               coalesce(sv.dispatched_at,sv.received_at,work_l.created_at),null::timestamptz
             from lots work_l join styles s on s.id=work_l.style_id
             join lot_route_entries lr on lr.lot_id=work_l.id and lr.sequence_no=work_l.current_route_sequence
             join station_visits sv on sv.lot_route_entry_id=lr.id
             where work_l.status in ('DISPATCHED','WAITING','AT_STATION','IN_PROCESS','IN_STORAGE','AT_QC','READY_FOR_DISPATCH','CANCELLED')
               and (sv.status in ('DISPATCHED','RECEIVED','ACTIVE','READY_FOR_DISPATCH')
                 or (work_l.status='CANCELLED' and (sv.dispatched_at is not null or sv.received_at is not null)))
               and exists(select 1 from process_executions pe
                 join processes p on p.id=pe.process_id join stations st on st.id=p.station_id
                 join effective_user_process_assignments a on a.process_id=p.id
                 where pe.station_visit_id=sv.id and a.user_id=%s
                   and a.active_on_shift and p.active and st.active
                   and (pe.status not in ('COMPLETED','SKIPPED','CANCELLED') or work_l.status in ('READY_FOR_DISPATCH','CANCELLED'))
                   and (work_l.status='CANCELLED' or not (pe.status='SKIPPED' and coalesce(pe.reason,'') like 'Superseded by Manager route revision:%%')))
               and not exists(select 1 from notifications existing
                 where existing.recipient_user_id=%s and existing.event_type='INCOMING_LOT'
                   and existing.payload->>'lotId'=work_l.id::text))
            """.formatted(user,user,user);
    }
    /** Filter before paging/counting, using only this manager's current assigned work. */
    static String pausedScope(UUID actor) {
        return "l.status in ('WAITING','AT_STATION','IN_PROCESS','IN_STORAGE','AT_QC') and exists(select 1 from process_executions paused_pe join processes paused_p on paused_p.id=paused_pe.process_id join stations paused_s on paused_s.id=paused_p.station_id join effective_user_process_assignments paused_a on paused_a.process_id=paused_p.id where paused_pe.station_visit_id=current_visit.id and paused_pe.status='PAUSED' and paused_a.user_id='"+actor+"'::uuid and paused_a.active_on_shift and paused_p.active and paused_s.active)";
    }
    /** Cancelled visibility follows the current assigned visit, never an unvisited future station. */
    static String cancelledScope(UUID actor) {
        return "exists(select 1 from station_visits cancelled_sv join lot_route_entries cancelled_lr on cancelled_lr.id=cancelled_sv.lot_route_entry_id join process_executions cancelled_pe on cancelled_pe.station_visit_id=cancelled_sv.id join processes cancelled_p on cancelled_p.id=cancelled_pe.process_id join stations cancelled_s on cancelled_s.id=cancelled_p.station_id join effective_user_process_assignments cancelled_a on cancelled_a.process_id=cancelled_p.id where cancelled_sv.lot_id=l.id and cancelled_lr.sequence_no=l.current_route_sequence and (cancelled_sv.dispatched_at is not null or cancelled_sv.received_at is not null) and cancelled_a.user_id='"+actor+"'::uuid and cancelled_a.active_on_shift and cancelled_p.active and cancelled_s.active)";
    }

}
