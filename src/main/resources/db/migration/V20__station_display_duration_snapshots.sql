-- Existing targets are the best available baseline; historical configuration
-- changes cannot be reconstructed. New executions capture their target once.
alter table process_executions add column planned_duration_seconds integer
  check (planned_duration_seconds > 0);
update process_executions pe set planned_duration_seconds=p.target_duration_seconds
from processes p where p.id=pe.process_id;

create function snapshot_process_duration() returns trigger language plpgsql as $$
begin
  select target_duration_seconds into new.planned_duration_seconds
  from processes where id=new.process_id;
  return new;
end;
$$;
create trigger process_execution_duration_snapshot before insert on process_executions
for each row execute function snapshot_process_duration();

create index ix_process_state_events_timeline
  on process_state_events(process_execution_id,occurred_at,id);
create index ix_station_visits_display on station_visits(station_id,lot_id);
