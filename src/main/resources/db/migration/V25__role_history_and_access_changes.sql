alter table roles add column access_version bigint not null default 0;
alter table refresh_tokens add column role_access_version bigint not null default 0;
alter table app_modules add column description varchar(600) not null default 'Custom Portal module. Work in Progress; no PAD production workflow.';
update app_modules set description='View production dashboards and permitted live summaries. Reports are a separate module.' where key='dashboard';
update app_modules set description='View and export permitted production reports and analysis.' where key='reports';
update app_modules set description='Create and maintain authorised processes and machines using registered NFC tags. Production execution remains a PAD workflow.' where key='process';
update app_modules set description='Create and maintain storage units and their NFC configuration. Operational storage placement and retrieval require PAD permissions.' where key='storage';
update app_modules set description='Register and maintain NFC tags and permitted asset assignments. PAD tag screens remain role-dependent.' where key='tags';
update app_modules set description='View and manage authorised shared styles and routes. Lot management is a separate module.' where key='styles';
update app_modules set description='Manage factory user accounts, assignments and account history. Only NW users can manage NW accounts.' where key='users';
update app_modules set description='Manage factory roles, Portal module grants and role history. Only NW users can manage the NW role.' where key='roles';
update app_modules set description='Create and view your own styles and edit permitted drafts. This does not grant shared Style Management; release actions remain role-dependent.' where key='newstyle';
update app_modules set description='View and manage permitted production lots and trolley links. Shop-floor execution requires the appropriate PAD role permissions.' where key='lots';
update app_modules set description='Create and maintain trolley records and availability. This does not grant production dispatch permissions.' where key='trolleys';

-- Custom roles are Portal-only in this UAT scope. Record changes to existing ones.
with previous as (
 select r.id,r.code,r.name,r.pc_access,r.active,
   coalesce((select jsonb_agg(module_key order by module_key) from role_modules where role_id=r.id),'[]'::jsonb) modules
 from roles r where not r.built_in and r.pad_access
), changed as (
 update roles r set pad_access=false,access_version=access_version+1 from previous p where r.id=p.id returning r.id
)
insert into audit_log(action,object_type,object_id,outcome,detail)
select 'UPDATE_ROLE','ROLE',p.id,'SUCCESS',jsonb_build_object(
 'before',jsonb_build_object('code',p.code,'name',p.name,'modules',p.modules,'pc_access',p.pc_access,'pad_access',true,'active',p.active),
 'after',jsonb_build_object('code',p.code,'name',p.name,'modules',p.modules,'pc_access',p.pc_access,'pad_access',false,'active',p.active))
from previous p join changed c on c.id=p.id;
update refresh_tokens set revoked_at=now() where revoked_at is null and user_id in (
 select ur.user_id from user_roles ur join roles r on r.id=ur.role_id where not r.built_in and r.access_version>0
);
