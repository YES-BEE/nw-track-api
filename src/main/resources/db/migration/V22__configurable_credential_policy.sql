-- Existing credentials were created under the four-digit PIN policy. Preserve
-- their hashes and sessions; the active policy decides whether an upgrade is due.
alter table users add column credential_policy_version varchar(100) not null
  default 'PIN:4:4:ASCII:v1';
