-- Cancellation preserves physical allocations. Removal is a separate audited Portal action.
alter table process_executions drop constraint process_executions_status_check;
alter table process_executions add constraint process_executions_status_check
 check(status in ('PENDING','IN_PROGRESS','PAUSED','BLOCKED','SKIPPED','COMPLETED','CANCELLED','SUSPENDED'));
create table lot_cancellations (
 id uuid primary key default gen_random_uuid(), lot_id uuid not null references lots(id),
 previous_status varchar(30) not null, previous_location_type varchar(30), previous_location_id uuid,
 route_snapshot jsonb not null, cancelled_by uuid not null references users(id),
 reason varchar(500) not null, cancelled_at timestamptz not null default now(),
 resumed_at timestamptz, resumed_by uuid references users(id), resume_reason varchar(500)
);
create unique index uq_open_lot_cancellation on lot_cancellations(lot_id) where resumed_at is null;
create table lot_cancellation_steps (
 cancellation_id uuid not null references lot_cancellations(id),
 execution_id uuid not null references process_executions(id), previous_status varchar(30) not null,
 primary key(cancellation_id,execution_id)
);
