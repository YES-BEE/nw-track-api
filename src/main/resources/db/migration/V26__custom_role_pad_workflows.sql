alter table roles add column pad_workflow varchar(32)
 check (pad_workflow in ('PROCESS_EXECUTION','PREPARATION_DISPATCH'));
update roles set pad_workflow='PROCESS_EXECUTION' where code='PROCESS_MANAGER';
update roles set pad_workflow='PREPARATION_DISPATCH' where code='STYLE_CONFIGURATOR';
-- V25 remains intact. Existing custom roles require explicit opt-in.
update app_modules set description='Manage factory roles, Portal module grants, PAD workflows and role history. Only NW users can manage the NW role.' where key='roles';
