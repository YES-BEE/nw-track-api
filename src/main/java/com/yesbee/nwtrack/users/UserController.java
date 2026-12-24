package com.yesbee.nwtrack.users;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yesbee.nwtrack.auth.AccessPolicy;
import com.yesbee.nwtrack.auth.NewCredential;
import com.yesbee.nwtrack.shared.*;
import com.yesbee.nwtrack.users.ProcessAssignmentService.Command;
import com.yesbee.nwtrack.users.ProcessAssignmentService.StationCommand;
import jakarta.validation.constraints.*;
import jakarta.validation.Valid;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController @RequestMapping("/api/v1/users") @Tag(name="Users")
public class UserController {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final ProcessAssignmentService assignments;
    private final AccessPolicy access;
    private final ObjectMapper json;
    public UserController(JdbcTemplate jdbc,PasswordEncoder passwords,ProcessAssignmentService assignments,AccessPolicy access,ObjectMapper json){
        this.jdbc=jdbc;this.passwords=passwords;this.assignments=assignments;this.access=access;this.json=json;
    }
    private void protect(UUID id){
        if(!access.role().equals("NW") && jdbc.queryForObject("select count(*) from user_roles ur join roles r on r.id=ur.role_id where ur.user_id=? and r.code='NW'",Integer.class,id)>0)
            throw new AccessDeniedException("Only NW users can manage NW accounts");
    }
    private void roleAllowed(String role){if("NW".equals(role)&&!access.role().equals("NW"))throw new AccessDeniedException("Only NW users can assign the NW role");}
    private void lock(UUID id){
        // Serialize NW membership/status changes before locking an individual account.
        jdbc.queryForList("select id from roles where code='NW' for update");
        jdbc.queryForObject("select id from users where id=? for update",UUID.class,id);
        protect(id);
    }
    private void guard(UUID id,boolean enabled,String newRole){
        String oldRole=(String)snapshot(id).get("role");
        if(!enabled&&id.equals(access.actor()))throw new BusinessRuleException("SELF_DEACTIVATION","You cannot deactivate your own account");
        if("NW".equals(oldRole)&&(!enabled||!"NW".equals(newRole)) && jdbc.queryForObject("select count(*) from users u join user_roles ur on ur.user_id=u.id join roles r on r.id=ur.role_id where u.enabled and r.code='NW' and u.id<>?",Integer.class,id)==0)
            throw new BusinessRuleException("LAST_ACTIVE_NW","The last active NW account must be retained");
    }
    private Map<String,Object> snapshot(UUID id){
        Map<String,Object> result=new LinkedHashMap<>(jdbc.queryForMap("select id,username,display_name,enabled,must_change_password,created_at,initial_password_expires_at from users where id=?",id));
        result.put("status",Boolean.TRUE.equals(result.get("enabled"))?"ACTIVE":"INACTIVE");
        result.put("role",jdbc.queryForList("select r.code from roles r join user_roles ur on ur.role_id=r.id where ur.user_id=?",String.class,id).stream().findFirst().orElse(null));
        result.put("processAssignments",assignments.list(id));result.put("stationAssignments",assignments.stations(id));return result;
    }
    @PostMapping @Transactional public Map<String,Object> create(@Valid @RequestBody CreateUser r){
        roleAllowed(r.role());jdbc.queryForList("select id from roles where code='NW' for update");
        UUID id=UUID.randomUUID();
        jdbc.update("insert into users(id,username,display_name,password_hash,enabled,must_change_password) values (?,?,?,?,?,true)",id,r.username().trim(),r.displayName().trim(),passwords.encode(r.initialPassword()),r.status()==null||r.status()==UserStatus.ACTIVE);
        setRole(id,r.role());assignments.replace(id,r.processAssignments(),r.stationAssignments());
        audit(id,"CREATED",null);return snapshot(id);
    }
    @GetMapping public ApiPage<Map<String,Object>> list(@RequestParam(required=false) UserStatus status,@RequestParam(required=false) String role){
        var page=Pages.options();List<Object> args=new ArrayList<>();
        String sql="select u.id from users u left join user_roles ur on ur.user_id=u.id left join roles r on r.id=ur.role_id where "+(access.role().equals("NW")?"true":"not exists(select 1 from user_roles protected_ur join roles protected_r on protected_r.id=protected_ur.role_id where protected_ur.user_id=u.id and protected_r.code='NW')");
        if(status!=null){sql+=" and u.enabled=?";args.add(status==UserStatus.ACTIVE);}
        if(role!=null&&!role.isBlank()){sql+=" and r.code=?";args.add(role);}
        if(!page.search().isEmpty()){sql+=" and (strpos(lower(u.username),lower(?))>0 or strpos(lower(u.display_name),lower(?))>0)";args.add(page.search());args.add(page.search());}
        return Pages.query(jdbc,new Pages.Options(page.page(),page.size(),""),sql+" order by lower(u.username),u.id",args.toArray()).map(row->snapshot((UUID)row.get("id")));
    }
    @GetMapping("/{id}") public Map<String,Object> get(@PathVariable UUID id){protect(id);return snapshot(id);}
    @GetMapping("/{id}/history") public ApiPage<Map<String,Object>> history(@PathVariable UUID id){
        protect(id);jdbc.queryForObject("select id from users where id=?",UUID.class,id);
        return Pages.query(jdbc,"select e.id,e.event_type,e.created_at,e.actor_id,u.display_name actor_name,e.before_snapshot::text before_json,e.after_snapshot::text after_json from user_account_events e join users u on u.id=e.actor_id where e.user_id=? order by e.created_at desc,e.id desc",id)
            .map(row->{row.put("before",parse((String)row.remove("before_json")));row.put("after",parse((String)row.remove("after_json")));return row;});
    }
    @PutMapping("/{id}") @Transactional public Map<String,Object> update(@PathVariable UUID id,@Valid @RequestBody UpdateUser r){
        lock(id);roleAllowed(r.role());var before=snapshot(id);
        boolean enabled=r.status()==null?Boolean.TRUE.equals(before.get("enabled")):r.status()==UserStatus.ACTIVE;
        guard(id,enabled,r.role());
        jdbc.update("update users set username=?,display_name=?,enabled=?,updated_at=now() where id=?",r.username().trim(),r.displayName().trim(),enabled,id);
        setRole(id,r.role());assignments.replace(id,r.processAssignments(),r.stationAssignments());
        if(!Objects.equals(before.get("enabled"),enabled)||!Objects.equals(before.get("role"),r.role())||!Objects.equals(before.get("username"),r.username().trim()))invalidate(id);
        audit(id,!Objects.equals(before.get("enabled"),enabled)?(enabled?"REACTIVATED":"DEACTIVATED"):"EDITED",before);return snapshot(id);
    }
    @DeleteMapping("/{id}") @Transactional public Map<String,Object> delete(@PathVariable UUID id){return changeStatus(id,false);}
    @PutMapping("/{id}/status") @Transactional public Map<String,Object> status(@PathVariable UUID id,@Valid @RequestBody StatusCommand r){return changeStatus(id,r.status()==UserStatus.ACTIVE);}
    private Map<String,Object> changeStatus(UUID id,boolean enabled){
        lock(id);var before=snapshot(id);guard(id,enabled,(String)before.get("role"));
        if(!Objects.equals(before.get("enabled"),enabled)){
            jdbc.update("update users set enabled=?,updated_at=now() where id=?",enabled,id);invalidate(id);
            audit(id,enabled?"REACTIVATED":"DEACTIVATED",before);
        }return snapshot(id);
    }
    @PutMapping("/{id}/roles") @Transactional public Map<String,Object> role(@PathVariable UUID id,@Valid @RequestBody RoleCommand r){
        lock(id);roleAllowed(r.role());var before=snapshot(id);guard(id,Boolean.TRUE.equals(before.get("enabled")),r.role());
        setRole(id,r.role());
        // A different operational role must not inherit obsolete assignments.
        if(!Objects.equals(before.get("role"),r.role())){assignments.replace(id,List.of(),List.of());invalidate(id);}
        audit(id,"ROLE_CHANGED",before);return snapshot(id);
    }
    @PutMapping("/{id}/assignments") @Transactional public Map<String,Object> assignments(@PathVariable UUID id,@Valid @RequestBody Assignments r){
        lock(id);var before=snapshot(id);assignments.replace(id,r.processAssignments(),r.stationAssignments());audit(id,"ASSIGNMENTS_CHANGED",before);return snapshot(id);
    }
    @PutMapping("/{id}/password") @Transactional public Map<String,Object> resetPassword(@PathVariable UUID id,@Valid @RequestBody PasswordReset r){
        lock(id);var before=snapshot(id);String current=jdbc.queryForObject("select password_hash from users where id=?",String.class,id);
        if(passwords.matches(r.temporaryPassword(),current))throw new IllegalArgumentException("New credential must differ from the current credential");
        jdbc.update("update users set password_hash=?,must_change_password=true,initial_password_expires_at=null,updated_at=now() where id=?",passwords.encode(r.temporaryPassword()),id);
        invalidate(id);audit(id,"PIN_RESET",before);return snapshot(id);
    }
    private void invalidate(UUID id){jdbc.update("update users set credential_version=credential_version+1 where id=?",id);jdbc.update("update refresh_tokens set revoked_at=now() where user_id=? and revoked_at is null",id);}
    private void setRole(UUID id,String role){UUID roleId=jdbc.queryForObject("select id from roles where code=? and active",UUID.class,role);jdbc.update("delete from user_roles where user_id=?",id);jdbc.update("insert into user_roles values (?,?)",id,roleId);}
    private String json(Object value){try{return json.writeValueAsString(value);}catch(JsonProcessingException e){throw new IllegalStateException(e);}}
    private Object parse(String value){try{return value==null?null:json.readValue(value,Map.class);}catch(JsonProcessingException e){throw new IllegalStateException(e);}}
    private void audit(UUID id,String type,Map<String,Object> before){
        var after=snapshot(id);
        jdbc.update("insert into user_account_events(user_id,actor_id,event_type,before_snapshot,after_snapshot) values (?,?,?,?::jsonb,?::jsonb)",id,UUID.fromString(access.token().getClaimAsString("accountId")),type,before==null?null:json(before),json(after));
        jdbc.update("insert into audit_log(actor_id,action,object_type,object_id,outcome,detail) values (?,?, 'USER',?,'SUCCESS',jsonb_build_object('eventType',?::text))",UUID.fromString(access.token().getClaimAsString("accountId")),"USER_"+type,id,type);
    }
    public record CreateUser(@NotBlank String username,@NotBlank String displayName,@NewCredential String initialPassword,@NotBlank String role,List<@Valid Command> processAssignments,UserStatus status,List<@Valid StationCommand> stationAssignments){@Override public String toString(){return "CreateUser[credentials=REDACTED]";}}
    public record UpdateUser(@NotBlank String username,@NotBlank String displayName,@NotBlank String role,List<@Valid Command> processAssignments,UserStatus status,List<@Valid StationCommand> stationAssignments){}
    public record RoleCommand(@NotBlank String role){}
    public record Assignments(List<@Valid Command> processAssignments,List<@Valid StationCommand> stationAssignments){}
    public enum UserStatus{ACTIVE,INACTIVE}
    public record StatusCommand(@NotNull UserStatus status){}
    public record PasswordReset(@NewCredential String temporaryPassword){@Override public String toString(){return "PasswordReset[credentials=REDACTED]";}}
}
