package com.yesbee.nwtrack.dashboard;

/** One row per eligible lot at the selected Station, shared by cards and totals. */
final class StationDisplaySql {
    private StationDisplaySql() {}

    static final String SOURCE = """
        with eligible as (
          select l.*,s.style_number,
            work.total_processes,work.unfinished_processes,work.skipped_processes,
            case when work.unfinished_processes>0 then 'PENDING'
                 when work.skipped_processes>0 then 'SKIPPED' else 'COMPLETED' end station_outcome,
            cv.id visit_id,cv.received_at,cv.dispatched_at,
            case when l.status in ('COMPLETED','CANCELLED') or cv.id is null then null
                 when cv.status='DISPATCHED' then 'INCOMING'
                 when cv.status in ('RECEIVED','ACTIVE','READY_FOR_DISPATCH') then
                   case when not exists(select 1 from process_executions current_work
                                        where current_work.station_visit_id=cv.id
                                          and current_work.status not in ('COMPLETED','SKIPPED'))
                        then 'READY_TO_DISPATCH' else 'CURRENT' end
                 else null end queue,
            cp.id execution_id,cp.process_id,cp.code process_code,cp.name process_name,
            cp.status process_status,cp.planned_duration_seconds,cp.started_at,
            cp.active_elapsed_seconds,
            cp.state_since,cp.pending_since,occupancy.stored_at,
            case when cp.started_at is null or cp.planned_duration_seconds is null then null
                 else greatest(cp.active_elapsed_seconds-cp.planned_duration_seconds,0) end delay_seconds,
            work.resolved_at,
            prev.id previous_station_id,prev.code previous_station_code,prev.name previous_station_name,
            nxt.id next_station_id,nxt.code next_station_code,nxt.name next_station_name,
            case l.current_location_type when 'STORAGE' then su.code when 'TROLLEY' then tr.code
                 when 'PROCESS_AREA' then loc.code end location_code,
            case l.current_location_type when 'STORAGE' then su.name when 'TROLLEY' then tr.code
                 when 'PROCESS_AREA' then loc.name end location_name,
            coalesce(machine_usage.machines,'[]'::jsonb)::text machines
          from lots l join styles s on s.id=l.style_id
          join lateral (
            select count(*) total_processes,
              count(*) filter(where pe.status not in ('COMPLETED','SKIPPED')) unfinished_processes,
              count(*) filter(where pe.status='SKIPPED') skipped_processes,
              max(pe.completed_at) resolved_at
            from station_visits sv join process_executions pe on pe.station_visit_id=sv.id
            where sv.lot_id=l.id and sv.station_id=:station
              and not (pe.status='SKIPPED' and coalesce(pe.reason,'') like 'Superseded by Manager route revision:%')
          ) work on work.total_processes>0
          left join lateral (
            select sv.* from station_visits sv join lot_route_entries lr on lr.id=sv.lot_route_entry_id
            where sv.lot_id=l.id and sv.station_id=:station and lr.sequence_no=l.current_route_sequence
              and exists(select 1 from process_executions live where live.station_visit_id=sv.id
                         and not (live.status='SKIPPED' and coalesce(live.reason,'') like 'Superseded by Manager route revision:%'))
          ) cv on true
          left join lateral (
            select pe.*,p.code,p.name,
              (select max(e.occurred_at) from process_state_events e
               where e.process_execution_id=pe.id and e.to_status=pe.status and e.occurred_at<=:snapshot) state_since,
              (select max(prior.completed_at) from process_executions prior
               where prior.station_visit_id=pe.station_visit_id and prior.sequence_no<pe.sequence_no
                 and not (prior.status='SKIPPED' and coalesce(prior.reason,'') like 'Superseded by Manager route revision:%')) pending_since,
              case when pe.started_at is null then null else
                floor(coalesce((
                  select sum(greatest(extract(epoch from (
                    least(coalesce(t.next_at,:snapshot),coalesce(pe.completed_at,:snapshot),:snapshot)
                    -greatest(t.occurred_at,pe.started_at))),0))
                  from (
                    select occurred_at,to_status,lead(occurred_at) over(order by occurred_at,sort_order,id) next_at
                    from (
                      select pe.started_at occurred_at,'IN_PROGRESS'::varchar to_status,0 sort_order,pe.id
                      union all
                      select e.occurred_at,e.to_status,1,e.id from process_state_events e
                      where e.process_execution_id=pe.id and e.occurred_at>=pe.started_at and e.occurred_at<=:snapshot
                    ) events
                  ) t where t.to_status='IN_PROGRESS'
                ),0))::bigint end active_elapsed_seconds
            from process_executions pe join processes p on p.id=pe.process_id
            where pe.station_visit_id=cv.id
              and not (pe.status='SKIPPED' and coalesce(pe.reason,'') like 'Superseded by Manager route revision:%')
            order by case pe.status when 'IN_PROGRESS' then 0 when 'PAUSED' then 1 when 'BLOCKED' then 2
                                   when 'PENDING' then 3 else 4 end,
                     case when pe.status in ('COMPLETED','SKIPPED') then -pe.sequence_no else pe.sequence_no end,pe.id
            limit 1
          ) cp on true
          left join lateral (
            select st.id,st.code,st.name from lot_route_entries lr join stations st on st.id=lr.station_id
            where lr.lot_id=l.id and lr.sequence_no<l.current_route_sequence
              and exists(select 1 from station_visits pv join process_executions pp on pp.station_visit_id=pv.id
                         where pv.lot_route_entry_id=lr.id and not (pp.status='SKIPPED' and coalesce(pp.reason,'') like 'Superseded by Manager route revision:%'))
            order by lr.sequence_no desc limit 1
          ) prev on true
          left join lateral (
            select st.id,st.code,st.name from lot_route_entries lr join stations st on st.id=lr.station_id
            where lr.lot_id=l.id and lr.sequence_no>l.current_route_sequence
              and exists(select 1 from station_visits nv join process_executions np on np.station_visit_id=nv.id
                         where nv.lot_route_entry_id=lr.id and not (np.status='SKIPPED' and coalesce(np.reason,'') like 'Superseded by Manager route revision:%'))
            order by lr.sequence_no limit 1
          ) nxt on true
          left join storage_locations su on l.current_location_type='STORAGE' and su.id=l.current_location_id
          left join storage_occupancies occupancy on occupancy.lot_id=l.id and occupancy.retrieved_at is null
            and l.current_location_type='STORAGE' and occupancy.storage_location_id=l.current_location_id
          left join trolleys tr on l.current_location_type='TROLLEY' and tr.id=l.current_location_id
          left join stations loc on l.current_location_type='PROCESS_AREA' and loc.id=l.current_location_id
          left join lateral (
            select jsonb_agg(jsonb_build_object('id',m.id,'name',m.name) order by m.name,m.id) machines
            from process_machine_usage pmu join machines m on m.id=pmu.machine_id
            where pmu.process_execution_id=cp.id and pmu.completed_at is null and l.current_location_type='PROCESS_AREA'
          ) machine_usage on true
          where l.status<>'CANCELLED' and (:style::uuid is null or l.style_id=:style)
            and /*visibility*/
        )
        """;
}
