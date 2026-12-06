alter table users add column credential_version bigint not null default 0
  check (credential_version >= 0);
-- Retain the legacy response field, but retire credential deadlines and cleanup.
update users set initial_password_expires_at=null where initial_password_expires_at is not null;
