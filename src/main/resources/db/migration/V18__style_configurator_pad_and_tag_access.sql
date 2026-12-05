-- Keep deployed reports/demo V12/V13 immutable. PAD/tag grants use a new version.
update roles set pad_access=true where code='STYLE_CONFIGURATOR';
insert into role_modules(role_id,module_key)
select id,'trolleys' from roles where code='STYLE_CONFIGURATOR'
on conflict do nothing;
insert into role_modules(role_id,module_key)
select id,'tags' from roles where code='STYLE_CONFIGURATOR'
on conflict do nothing;
