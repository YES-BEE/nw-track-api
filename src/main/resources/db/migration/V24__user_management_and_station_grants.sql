create table user_station_grants (
 user_id uuid not null references users(id),
 station_id uuid not null references stations(id),
 all_processes boolean not null default false,
 assigned_at timestamptz not null default now(),
 primary key(user_id,station_id)
);
insert into user_station_grants(user_id,station_id)
 select distinct a.user_id,p.station_id from user_process_assignments a join processes p on p.id=a.process_id;
update user_process_assignments set active_on_shift=true;
alter table user_process_assignments alter column active_on_shift set default true;

-- Dynamic expansion means a newly created process is included without editing users.
create view effective_user_process_assignments as
 select user_id,process_id,true active_on_shift from user_process_assignments
 union
 select g.user_id,p.id,true from user_station_grants g join processes p on p.station_id=g.station_id
 where g.all_processes;

create table user_account_events (
 id uuid primary key default gen_random_uuid(),
 user_id uuid not null references users(id),
 actor_id uuid not null references users(id),
 event_type varchar(40) not null,
 before_snapshot jsonb,
 after_snapshot jsonb not null,
 created_at timestamptz not null default now()
);
create index ix_user_account_events_history on user_account_events(user_id,created_at desc,id);
