-- Existing data intentionally retains an unspecified unit.
alter table styles add column quantity_unit varchar(8) check(quantity_unit in ('KG','PIECES'));
alter table styles add column lot_allocation jsonb;
alter table styles add column last_group_sequence bigint not null default 0;
alter table styles alter column lot_quantity type numeric(18,2);
alter table lots alter column quantity type numeric(18,2);
alter table lots alter column original_quantity type numeric(18,2);
alter table lots add column quantity_unit varchar(8) check(quantity_unit in ('KG','PIECES'));
alter table lot_quantity_changes alter column old_quantity type numeric(18,2);
alter table lot_quantity_changes alter column new_quantity type numeric(18,2);
alter table qc_inspections alter column inspected_quantity type numeric(18,2);
alter table qc_inspections alter column good_quantity type numeric(18,2);
alter table qc_inspections alter column rejected_quantity type numeric(18,2);
create table lot_production_groups (
 id uuid primary key,style_id uuid not null references styles(id),reference varchar(150) not null unique,
 quantity_unit varchar(8) check(quantity_unit in ('KG','PIECES')),total_quantity numeric(18,2),target_lot_size numeric(18,2),
 allocation_mode varchar(32),created_by uuid references users(id),created_at timestamptz not null default now()
);
alter table lots add column group_id uuid references lot_production_groups(id);
create index ix_lots_production_group on lots(group_id,lot_sequence);
create table lot_journey_events (
 id uuid primary key default gen_random_uuid(),lot_id uuid not null references lots(id),
 station_visit_id uuid,process_execution_id uuid,
 event_type varchar(64) not null,occurred_at timestamptz not null default now(),actor_id uuid references users(id),
 detail jsonb not null default '{}'::jsonb
);
create index ix_lot_journey_events_time on lot_journey_events(lot_id,occurred_at,id);
