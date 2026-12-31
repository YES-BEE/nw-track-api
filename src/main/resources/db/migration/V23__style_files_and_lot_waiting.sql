-- Add style attachment storage and explicit lot waiting-duration tracking.
alter table lots
  add column waiting_started_at timestamptz,
  add column waiting_duration_seconds bigint not null default 0
    check (waiting_duration_seconds >= 0);

update style_lot_number_prefixes slnp
set prefix = replace(regexp_replace(s.style_number, '[^A-Za-z0-9 ]', '', 'g'), ' ', '_')
from styles s
where s.id = slnp.style_id;

create table style_files (
  id uuid primary key default gen_random_uuid(),
  style_id uuid not null references styles(id) on delete cascade,
  storage_key varchar(100) not null unique,
  original_filename varchar(255) not null,
  content_type varchar(120) not null,
  file_size bigint not null check (file_size between 1 and 5242880),
  uploaded_by uuid references users(id),
  uploaded_at timestamptz not null default now()
);
create index ix_style_files_style on style_files(style_id, uploaded_at, id);
