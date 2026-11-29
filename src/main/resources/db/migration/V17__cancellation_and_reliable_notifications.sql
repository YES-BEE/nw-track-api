-- Consolidated, unapplied V17 release: cancellation cleanup and durable notifications.
-- Replaces the draft V17/V18/V19 sequence. V1-V16 remain unchanged.
alter table process_executions drop constraint process_executions_status_check;
alter table process_executions add constraint process_executions_status_check
 check(status in ('PENDING','IN_PROGRESS','PAUSED','BLOCKED','SKIPPED','COMPLETED','CANCELLED'));
alter table process_executions add column cancelled_at timestamptz;

alter table outbox_events add column attempt_count integer not null default 0 check(attempt_count>=0);
alter table outbox_events add column next_attempt_at timestamptz not null default now();
alter table outbox_events add column failed_at timestamptz;
alter table outbox_events add column last_error varchar(2000);
drop index ix_outbox_pending;
create index ix_outbox_due on outbox_events(next_attempt_at,created_at,id)
 where published_at is null and failed_at is null;
create index ix_outbox_lot on outbox_events(aggregate_id,event_type);
create unique index uq_work_ready_execution on outbox_events((payload->>'executionId')) where event_type='WORK_READY';
create unique index uq_lot_cancelled_event on outbox_events(aggregate_id) where event_type='LOT_CANCELLED';

alter table notifications add column source_event_id uuid references outbox_events(id);
create unique index uq_notification_event_recipient on notifications(source_event_id,recipient_user_id)
 where source_event_id is not null;
create index ix_notifications_lot_audience on notifications((payload->>'lotId'),event_type,recipient_user_id);

create table notification_deliveries (
 id uuid primary key,
 source_event_id uuid not null references outbox_events(id),
 delivery_key varchar(150) not null,
 recipient_user_id uuid references users(id) on delete cascade,
 station_id uuid references stations(id),
 lot_id uuid references lots(id),
 -- Route revisions can replace visits/executions without deleting delivery history.
 visit_id uuid references station_visits(id) on delete set null,
 execution_id uuid references process_executions(id) on delete set null,
 event_type varchar(100) not null,
 payload jsonb not null,
 created_at timestamptz not null default now(),
 delivered_at timestamptz,
 discarded_at timestamptz,
 attempt_count integer not null default 0 check(attempt_count>=0),
 next_attempt_at timestamptz not null default now(),
 failed_at timestamptz,
 last_error varchar(2000),
 unique(source_event_id,delivery_key),
 check ((recipient_user_id is not null) <> (station_id is not null))
);
create index ix_delivery_due on notification_deliveries(next_attempt_at,created_at,id)
 where delivered_at is null and discarded_at is null and failed_at is null;
create index ix_delivery_lot on notification_deliveries(lot_id) where delivered_at is null;

-- Repair reservations stranded by cancellations made before this migration.
insert into process_state_events(process_execution_id,from_status,to_status,reason,occurred_at)
select pe.id,pe.status,'CANCELLED',l.cancellation_reason,coalesce(l.cancelled_at,now())
from process_executions pe join station_visits sv on sv.id=pe.station_visit_id join lots l on l.id=sv.lot_id
where l.status='CANCELLED' and pe.status not in ('COMPLETED','SKIPPED','CANCELLED');
update process_executions pe set status='CANCELLED',cancelled_at=coalesce(l.cancelled_at,now()),
 reason=l.cancellation_reason,version=pe.version+1
from station_visits sv join lots l on l.id=sv.lot_id
where pe.station_visit_id=sv.id and l.status='CANCELLED' and pe.status not in ('COMPLETED','SKIPPED','CANCELLED');
create temporary table cancelled_machine_usage on commit drop as
select pmu.id,pmu.machine_id,coalesce(l.cancelled_at,now()) ended_at
from process_machine_usage pmu join process_executions pe on pe.id=pmu.process_execution_id
join station_visits sv on sv.id=pe.station_visit_id join lots l on l.id=sv.lot_id
where l.status='CANCELLED' and pmu.completed_at is null;
update process_machine_usage pmu set completed_at=c.ended_at,reason=coalesce(pmu.reason,'Lot cancelled')
from cancelled_machine_usage c where pmu.id=c.id;
update machines m set status=case when not m.active then 'INACTIVE'
 when m.status in ('DOWN','MAINTENANCE') then m.status else 'AVAILABLE' end,version=m.version+1
where m.id in(select machine_id from cancelled_machine_usage)
and not exists(select 1 from process_machine_usage pmu where pmu.machine_id=m.id and pmu.completed_at is null);
update station_visits sv set status='CANCELLED',version=sv.version+1
from lots l where sv.lot_id=l.id and l.status='CANCELLED' and sv.status not in ('COMPLETED','CANCELLED');
update lot_route_entries lr set status='CANCELLED'
from lots l where lr.lot_id=l.id and l.status='CANCELLED' and lr.status<>'COMPLETED';
