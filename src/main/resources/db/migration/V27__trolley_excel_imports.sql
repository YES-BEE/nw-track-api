create table trolley_imports (
 id uuid primary key,
 owner_id uuid not null references users(id),
 filename varchar(255) not null,
 mode varchar(10) not null check(mode in ('CREATE','MATCH')),
 state varchar(30) not null,
 revision integer not null default 0,
 file_bytes bigint not null,
 processed_rows integer not null default 0,
 message text,
 result jsonb not null default '{}'::jsonb,
 created_at timestamptz not null default now(),
 expires_at timestamptz not null default now()+interval '24 hours',
 completed_at timestamptz
);
create index ix_trolley_import_jobs on trolley_imports(state,created_at);
create table trolley_import_rows (
 import_id uuid not null references trolley_imports(id) on delete cascade,
 row_number integer not null,
 code text not null,
 tag_name text not null,
 uid text not null,
 base_issues jsonb not null default '[]'::jsonb,
 issues jsonb not null default '[]'::jsonb,
 trolley_id uuid references trolleys(id),
 tag_id uuid references nfc_tags(id),
 unchanged boolean not null default false,
 primary key(import_id,row_number)
);
create index ix_import_row_code on trolley_import_rows(import_id,upper(btrim(code)));
create index ix_import_row_uid on trolley_import_rows(import_id,upper(btrim(uid))) where btrim(uid)<>'';
