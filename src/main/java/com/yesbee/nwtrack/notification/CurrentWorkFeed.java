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
             where work_l.status in ('DISPATCHED','AT_STATION','IN_PROCESS','IN_STORAGE','AT_QC','READY_FOR_DISPATCH')
               and sv.status in ('DISPATCHED','RECEIVED','ACTIVE','READY_FOR_DISPATCH')
               and exists(select 1 from process_executions pe
                 join processes p on p.id=pe.process_id join stations st on st.id=p.station_id
                 join effective_user_process_assignments a on a.process_id=p.id
                 where pe.station_visit_id=sv.id and a.user_id=%s
                   and a.active_on_shift and p.active and st.active
                   and (pe.status not in ('COMPLETED','SKIPPED','CANCELLED') or work_l.status='READY_FOR_DISPATCH')
                   and not (pe.status='SKIPPED' and coalesce(pe.reason,'') like 'Superseded by Manager route revision:%%'))
               and not exists(select 1 from notifications existing
                 where existing.recipient_user_id=%s and existing.event_type='INCOMING_LOT'
                   and existing.payload->>'lotId'=work_l.id::text))
            """.formatted(user,user,user);
    }
}
