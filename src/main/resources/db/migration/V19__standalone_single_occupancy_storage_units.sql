-- Storage Units are independent assets. Production context belongs to the
-- occupancy event, never to the unit. Existing unit/occupancy IDs are preserved.
update nfc_assignment_history set unassigned_at=now(), reason='Storage Areas retired'
where unassigned_at is null and asset_type='STORAGE_AREA';
update nfc_tags set active=false,asset_type=null,storage_area_id=null,version=version+1
where storage_area_id is not null;

alter table nfc_tags drop constraint nfc_tags_exactly_one_asset;
alter table nfc_tags drop constraint nfc_tags_asset_type_check;
alter table nfc_tags drop column storage_area_id;
alter table storage_locations drop column storage_area_id;
alter table storage_locations drop column station_id;
drop table storage_areas;

alter table nfc_tags add constraint nfc_tags_asset_type_check
  check(asset_type in ('TROLLEY','STATION','PROCESS','MACHINE','STORAGE_UNIT'));
alter table nfc_tags add constraint nfc_tags_exactly_one_asset check (
 (asset_type is null and num_nonnulls(trolley_id,storage_location_id,station_id,process_id,machine_id)=0 and not active)
 or (asset_type is not null and num_nonnulls(trolley_id,storage_location_id,station_id,process_id,machine_id)=1 and
 (asset_type<>'TROLLEY' or trolley_id is not null) and (asset_type<>'STATION' or station_id is not null) and
 (asset_type<>'PROCESS' or process_id is not null) and (asset_type<>'MACHINE' or machine_id is not null) and
 (asset_type<>'STORAGE_UNIT' or storage_location_id is not null)));

-- Conflicting legacy codes, tags or occupancies intentionally abort migration;
-- resolve them or reset the disposable development database before retrying.
create unique index uq_storage_unit_code_ci on storage_locations(upper(btrim(code)));
create unique index uq_active_storage_unit on storage_occupancies(storage_location_id) where retrieved_at is null;
create unique index uq_active_nfc_storage_unit on nfc_tags(storage_location_id)
  where active and storage_location_id is not null;

-- Legacy units without tags can be configured before being reactivated.
update storage_locations sl set active=false,version=version+1
where not exists(select 1 from nfc_tags n where n.storage_location_id=sl.id and n.active and n.status='ACTIVE');

-- Deferred checks allow atomic tag replacement while ensuring every active
-- unit has exactly one usable tag at commit, even for direct SQL writes.
create function nwtrack_storage_unit_tag_required() returns trigger language plpgsql as $$
declare unit_id uuid;
begin
 if TG_TABLE_NAME='storage_locations' then
   unit_id:=coalesce(new.id,old.id);
 else
   unit_id:=coalesce(old.storage_location_id,new.storage_location_id);
 end if;
 if exists(select 1 from storage_locations where id=unit_id and active)
    and (select count(*) from nfc_tags where storage_location_id=unit_id and active and status='ACTIVE')<>1 then
   raise exception 'An active Storage Unit requires exactly one NFC tag' using errcode='23514';
 end if;
 return null;
end $$;
create constraint trigger trg_storage_unit_tag_required
after insert or update on storage_locations deferrable initially deferred
for each row execute function nwtrack_storage_unit_tag_required();
create constraint trigger trg_storage_tag_required
after insert or update or delete on nfc_tags deferrable initially deferred
for each row execute function nwtrack_storage_unit_tag_required();

comment on column storage_occupancies.station_id is
 'Production Station at storage entry; historical context, not Storage Unit ownership';
