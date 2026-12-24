package com.yesbee.nwtrack.auth;

import com.yesbee.nwtrack.shared.BusinessRuleException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import com.yesbee.nwtrack.shared.ApiPage;
import com.yesbee.nwtrack.shared.Pages;
import org.springframework.security.access.AccessDeniedException;

@RestController @RequestMapping("/api/v1/access-roles")
public class RoleController {
    private final JdbcTemplate jdbc;private final AccessPolicy access;private final ObjectMapper json;
    public RoleController(JdbcTemplate jdbc,AccessPolicy access,ObjectMapper json){this.jdbc=jdbc;this.access=access;this.json=json;}
    private static final String ROLE_SELECT="select id,code,name,description,built_in,active,pc_access,pad_access,pad_workflow from roles";
    @GetMapping public ApiPage<Map<String,Object>> list(@RequestParam(defaultValue="false") boolean includeInactive){
        return Pages.query(jdbc,ROLE_SELECT+" where "+(includeInactive?"true":"active")+(access.role().equals("NW")?"":" and code<>'NW'")+" order by built_in desc,name,id").map(this::view);
    }
    private Map<String,Object> view(Map<String,Object> row){
        UUID id=(UUID)row.remove("id");row.put("permissions",jdbc.queryForList("select permission from role_permissions where role_id=? order by permission",String.class,id));row.put("modules",jdbc.queryForList("select rm.module_key from role_modules rm join app_modules m on m.key=rm.module_key where rm.role_id=? and m.active order by rm.module_key",String.class,id));return row;
    }
    @GetMapping("/options") public ApiPage<Map<String,Object>> options(){return Pages.query(jdbc,"select code,name,pad_access,pad_workflow from roles where active"+(access.role().equals("NW")?"":" and code<>'NW'")+" order by name");}
    @GetMapping("/permissions") public Set<String> permissions(){return AccessPolicy.PERMISSIONS;}
    @PostMapping @Transactional public Map<String,Object> create(@Valid @RequestBody CreateRole r){
        String name=r.name().trim();if(name.isBlank())throw new IllegalArgumentException("Role name is required");
        UUID id=UUID.randomUUID();String code="CUSTOM_"+id.toString().replace("-","");
        jdbc.update("insert into roles(id,code,name,description,built_in,pc_access,pad_access) values (?,?,?,?,false,?,?)",id,code,name,name,r.pcAccess()==null||r.pcAccess(),Boolean.TRUE.equals(r.padAccess()));
        save(id,code,r.modules(),r.permissions(),r.pcAccess()==null?!PadWorkflows.PROCESS.equals(r.padWorkflow()):r.pcAccess(),Boolean.TRUE.equals(r.padAccess()),r.padWorkflow());audit("CREATE_ROLE",id,null);
        return view(jdbc.queryForMap(ROLE_SELECT+" where id=?",id));
    }
    @PutMapping("/{code}") @Transactional public ApiPage<Map<String,Object>> update(@PathVariable String code,@Valid @RequestBody RoleCommand r){
        if(code.equals("NW")&&!access.role().equals("NW"))throw new AccessDeniedException("Only NW users can manage the NW role");
        var role=jdbc.queryForMap("select id,pc_access,pad_access,pad_workflow from roles where code=? and active for update",code);UUID id=(UUID)role.get("id");
        var before=snapshot(id);
        if(r.modules()==null&&r.permissions()==null)throw new IllegalArgumentException("modules or permissions is required");
        save(id,code,r.modules(),r.permissions(),r.pcAccess()==null?(Boolean)role.get("pc_access"):r.pcAccess(),r.padAccess()==null?(Boolean)role.get("pad_access"):r.padAccess(),r.padWorkflow()==null?(String)role.get("pad_workflow"):r.padWorkflow());
        var after=snapshot(id);
        if(!Objects.equals(before.get("pad_workflow"),after.get("pad_workflow"))||!before.get("modules").equals(after.get("modules"))||!before.get("permissions").equals(after.get("permissions"))||!before.get("pc_access").equals(after.get("pc_access"))||!before.get("pad_access").equals(after.get("pad_access"))){
            jdbc.update("update roles set access_version=access_version+1 where id=?",id);
            jdbc.update("update refresh_tokens set revoked_at=now() where revoked_at is null and user_id in(select user_id from user_roles where role_id=?)",id);
        }
        if(!before.equals(after))audit("UPDATE_ROLE",id,before);
        return list(false);
    }
    @DeleteMapping("/{code}") @Transactional public Map<String,Object> delete(@PathVariable String code){
        protect(code);
        var role=jdbc.queryForMap("select id,built_in from roles where code=? and active for update",code);UUID id=(UUID)role.get("id");
        if(Boolean.TRUE.equals(role.get("built_in")))throw new BusinessRuleException("BUILT_IN_ROLE","Built-in roles cannot be deleted");
        if(jdbc.queryForObject("select count(*) from user_roles where role_id=?",Integer.class,id)>0)throw new BusinessRuleException("ROLE_IN_USE","Reassign every user before deleting this role");
        var before=snapshot(id);
        jdbc.update("update roles set active=false where id=?",id);audit("DELETE_ROLE",id,before);return Map.of("code",code,"active",false);
    }
    private void save(UUID id,String code,Set<String> requestedModules,Set<String> permissions,boolean pc,boolean pad,String workflow){
        if(permissions!=null&&!AccessPolicy.PERMISSIONS.containsAll(permissions))throw new IllegalArgumentException("Unknown permission");
        Set<String> modules=requestedModules==null?fromPermissions(permissions):new HashSet<>(requestedModules);
        String previous=jdbc.queryForObject("select pad_workflow from roles where id=?",String.class,id);
        if(code.startsWith("CUSTOM_")) {
            if(pad) {
                if(!Set.of(PadWorkflows.PROCESS,PadWorkflows.PREPARATION).contains(workflow==null?"":workflow))throw new IllegalArgumentException("Select a supported PAD workflow");
                if(PadWorkflows.PROCESS.equals(workflow)&&(!modules.isEmpty()||pc))throw new IllegalArgumentException("Process Execution requires no Portal modules and PC access disabled");
                if(PadWorkflows.PREPARATION.equals(workflow)&&(!modules.equals(PadWorkflows.PREPARATION_MODULES)||!pc))throw new IllegalArgumentException("Preparation and Dispatch requires exactly New Style, Lots, Process, Tags, Storage and Trolleys modules with PC access enabled");
                var required=PadWorkflows.permissions(workflow);
                if(permissions!=null&&!permissions.equals(required))throw new IllegalArgumentException("Permissions must match the selected PAD workflow");
                permissions=required;
            } else {
                workflow=null;
                if(previous!=null)permissions=Set.of("READ");
            }
            if(!Objects.equals(previous,workflow)&&PadWorkflows.PREPARATION.equals(workflow)&&jdbc.queryForObject("select (select count(*) from user_process_assignments where user_id in(select user_id from user_roles where role_id=?))+(select count(*) from user_station_grants where user_id in(select user_id from user_roles where role_id=?))",Integer.class,id,id)>0)
                throw new IllegalArgumentException("Clear existing user process assignments before selecting Preparation and Dispatch; Station 0 access is automatic");
        } else {
            if(workflow!=null&&!Objects.equals(previous,workflow))throw new IllegalArgumentException("Built-in PAD workflows cannot be changed");
            workflow=previous;
        }
        jdbc.update("update roles set pad_workflow=? where id=?",workflow,id);
        if(code.equals("STYLE_CONFIGURATOR")){modules.add("newstyle");if(modules.contains("styles"))throw new IllegalArgumentException("Style Configurator cannot have Style Management; use another role for editing");}
        for(String key:modules)if(jdbc.queryForObject("select count(*) from app_modules where key=? and active",Integer.class,key)==0)throw new IllegalArgumentException("Unknown module: "+key);
        if(Set.of("NW","ADMIN_IT").contains(code)&&(!pc||!modules.containsAll(Set.of("roles","users"))||(permissions!=null&&!permissions.containsAll(Set.of("ROLES","USERS","READ")))))throw new IllegalArgumentException("NW and IT Admin must retain PC user and role administration access");
        jdbc.update("update roles set pc_access=?,pad_access=? where id=?",pc,pad,id);
        jdbc.update("delete from role_modules where role_id=?",id);for(String key:modules)jdbc.update("insert into role_modules values (?,?)",id,key);
        if(permissions!=null){jdbc.update("delete from role_permissions where role_id=?",id);for(String p:permissions)jdbc.update("insert into role_permissions values (?,?)",id,p);}
        else jdbc.update("insert into role_permissions values (?,'READ') on conflict do nothing",id);
    }
    private Set<String> fromPermissions(Set<String> permissions){
        Set<String> result=new HashSet<>();if(permissions==null)return result;
        if(permissions.contains("CONFIGURE"))result.addAll(Set.of("process","storage","tags"));
        if(permissions.contains("REPORTS"))result.addAll(Set.of("dashboard","reports"));
        if(permissions.contains("STYLES"))result.add("styles");if(permissions.contains("USERS"))result.add("users");if(permissions.contains("ROLES"))result.add("roles");return result;
    }
    private void protect(String code){
        if("NW".equals(code)&&!"NW".equals(access.role()))throw new AccessDeniedException("Only NW users can manage the NW role");
    }
    private Map<String,Object> snapshot(UUID id){
        var result=new LinkedHashMap<>(view(jdbc.queryForMap(ROLE_SELECT+" where id=?",id)));
        var names=new LinkedHashMap<String,Object>();
        for(var module:jdbc.queryForList("select m.key,m.name from app_modules m join role_modules rm on rm.module_key=m.key where rm.role_id=? order by m.key",id))names.put((String)module.get("key"),module.get("name"));
        result.put("moduleNames",names);return result;
    }
    private String encode(Object value){try{return json.writeValueAsString(value);}catch(Exception ex){throw new IllegalStateException("Could not record role history",ex);}}
    private Object decode(String value){try{return value==null?null:json.readValue(value,Map.class);}catch(Exception ex){throw new IllegalStateException("Could not read role history",ex);}}
    @GetMapping("/{code}/history") public ApiPage<Map<String,Object>> history(@PathVariable String code){
        protect(code);UUID id=jdbc.queryForObject("select id from roles where code=?",UUID.class,code);
        return Pages.query(jdbc,"select a.id,a.action event_type,a.occurred_at created_at,coalesce(u.display_name,'System') actor_name,a.detail->'before' before_value,a.detail->'after' after_value from audit_log a left join users u on u.id=a.actor_id where a.object_type='ROLE' and a.object_id=? order by a.occurred_at desc,a.id desc",id)
            .map(row->{Object before=row.remove("before_value"),after=row.remove("after_value");row.put("before",before==null?null:decode(before.toString()));row.put("after",after==null?Map.of():decode(after.toString()));return row;});
    }
    private void audit(String action,UUID id,Map<String,Object> before){
        var detail=new LinkedHashMap<String,Object>();detail.put("before",before);detail.put("after",snapshot(id));
        jdbc.update("insert into audit_log(actor_id,action,object_type,object_id,outcome,detail) values (?,?,'ROLE',?,'SUCCESS',?::jsonb)",access.actor(),action,id,encode(detail));
    }
    public record CreateRole(@NotBlank @Size(max=80) String name,@NotNull Set<String> modules,Boolean pcAccess,Boolean padAccess,Set<String> permissions,String padWorkflow){}
    public record RoleCommand(Boolean pcAccess,Boolean padAccess,Set<String> permissions,Set<String> modules,String padWorkflow){}
}
