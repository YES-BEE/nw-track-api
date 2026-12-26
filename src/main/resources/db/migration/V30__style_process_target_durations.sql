-- Duration belongs to a recipe occurrence. Existing execution snapshots are immutable here.
alter table style_processes add column target_duration_seconds integer check(target_duration_seconds>0);
update style_processes sp set target_duration_seconds=p.target_duration_seconds from processes p where p.id=sp.process_id;
alter table process_executions add column style_process_sequence integer check(style_process_sequence>0);
drop trigger process_execution_duration_snapshot on process_executions;
drop function snapshot_process_duration();
-- Open cancellation snapshots were captured when duration still came from the process master.
update lot_cancellations c set route_snapshot=(
 select coalesce(jsonb_agg(step || jsonb_build_object('target_duration_seconds',p.target_duration_seconds) order by ordinal),'[]'::jsonb)
 from jsonb_array_elements(c.route_snapshot) with ordinality item(step,ordinal)
 left join processes p on p.id=(step->>'process_id')::uuid
) where c.resumed_at is null;
