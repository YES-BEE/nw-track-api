package com.yesbee.nwtrack.masterdata;

import com.yesbee.nwtrack.shared.ActorResolver;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import com.yesbee.nwtrack.shared.ApiPage;
import com.yesbee.nwtrack.shared.Pages;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.yesbee.nwtrack.auth.AccessPolicy;
import com.yesbee.nwtrack.shared.BusinessRuleException;

@RestController @RequestMapping("/api/v1") @Tag(name="NFC asset administration")
@PreAuthorize("isAuthenticated()")
public class AssetAdministrationController {
    private final JdbcTemplate jdbc;private final NfcAssetService nfc;private final ActorResolver actors;private final ConfigurationService configurations;private final AccessPolicy access;
    public AssetAdministrationController(JdbcTemplate jdbc,NfcAssetService nfc,ActorResolver actors,ConfigurationService configurations,AccessPolicy access){this.jdbc=jdbc;this.nfc=nfc;this.actors=actors;this.configurations=configurations;this.access=access;}

    @PostMapping("/machines") @Transactional public Map<String,Object> createMachine(@Valid @RequestBody MachineCommand r,@AuthenticationPrincipal Jwt jwt){return saveMachine(null,r,actors.id(jwt));}
    @GetMapping("/machines") @PreAuthorize("isAuthenticated()") public ApiPage<Map<String,Object>> machines(){return Pages.query(jdbc,MACHINE_SELECT+" where "+access.processPredicate("m.process_id")+" order by s.code,m.name").map(this::machineView);}
    @GetMapping("/machines/{id}") @PreAuthorize("isAuthenticated()") public Map<String,Object> machine(@PathVariable UUID id){return machineView(one(MACHINE_SELECT+" where m.id=?",id));}
    @PutMapping("/machines/{id}") @Transactional public Map<String,Object> updateMachine(@PathVariable UUID id,@Valid @RequestBody MachineCommand r,@AuthenticationPrincipal Jwt jwt){return saveMachine(id,r,actors.id(jwt));}
    @PatchMapping("/machines/{id}/status") public Map<String,Object> machineStatus(@PathVariable UUID id,@Valid @RequestBody MachineStatus r){jdbc.update("update machines set status=?,active=?<>'INACTIVE',version=version+1 where id=?",r.status(),r.status(),id);return machine(id);}

    @PostMapping("/nfc-assignments") public Map<String,Object> register(@Valid @RequestBody NfcAssignment r,@AuthenticationPrincipal Jwt jwt){access.asset(r.assetType(),r.assetId());UUID id=nfc.registerAndAssign(r.uid(),r.assetType(),r.assetId(),actors.id(jwt),r.reason());return tag(id);}
    @PutMapping("/nfc-assignments/{tagId}") public Map<String,Object> reassign(@PathVariable UUID tagId,@Valid @RequestBody NfcReassignment r,@AuthenticationPrincipal Jwt jwt){access.asset(r.assetType(),r.assetId());nfc.assign(tagId,r.assetType(),r.assetId(),actors.id(jwt),r.reason());return tag(tagId);}
    @DeleteMapping("/nfc-assignments/{tagId}") public void deactivate(@PathVariable UUID tagId,@RequestBody @Valid Reason r,@AuthenticationPrincipal Jwt jwt){nfc.unassign(tagId,actors.id(jwt),r.reason());}
    @GetMapping("/nfc-assignments/{tagId}/history") public ApiPage<Map<String,Object>> history(@PathVariable UUID tagId){return Pages.query(jdbc,"select asset_type,asset_id,assigned_by,assigned_at,unassigned_by,unassigned_at,reason from nfc_assignment_history where nfc_tag_id=? order by assigned_at,id",tagId);}

    @DeleteMapping("/machines/{id}") @Transactional public Map<String,Object> deleteMachine(@PathVariable UUID id,@AuthenticationPrincipal Jwt jwt){
        jdbc.queryForObject("select id from machines where id=? for update",UUID.class,id);
        if(jdbc.queryForObject("select count(*) from process_machine_usage where machine_id=? and completed_at is null",Integer.class,id)>0)throw new IllegalArgumentException("Device is in use");
        for(UUID tag:jdbc.queryForList("select id from nfc_tags where machine_id=? and active",UUID.class,id))nfc.unassign(tag,actors.id(jwt),"Device deleted");
        jdbc.update("update machines set active=false,status='INACTIVE',version=version+1 where id=?",id);return machine(id);
    }
    private String selectedUid(String uid,List<String> legacy,UUID tagId){
        if(legacy!=null){if(legacy.size()!=1)throw new IllegalArgumentException("Select exactly one registered NFC tag");if(uid!=null&&!uid.equalsIgnoreCase(legacy.getFirst()))throw new IllegalArgumentException("Conflicting NFC selections");uid=legacy.getFirst();}
        return configurations.registeredUid(uid,tagId);
    }
    private Map<String,Object> saveMachine(UUID existing,MachineCommand r,UUID actor){
        access.readProcess(r.processId());UUID station=jdbc.queryForObject("select station_id from processes where id=? and active and nfc_mode='DEVICES'",UUID.class,r.processId());
        if(r.stationId()!=null&&!station.equals(r.stationId()))throw new IllegalArgumentException("Device station is derived from its owning process");
        UUID id=existing==null?UUID.randomUUID():existing;
        String type=r.type()==null||r.type().isBlank()?(existing==null?"GENERAL":jdbc.queryForObject("select machine_type from machines where id=?",String.class,id)):r.type().trim();
        String uid=selectedUid(r.nfcUid(),r.nfcUids(),r.tagId());
        if(existing==null)jdbc.update("insert into machines(id,station_id,process_id,name,description,machine_type) values (?,?,?,?,?,?)",id,station,r.processId(),r.name().trim(),r.description(),type);
        else {
            jdbc.queryForObject("select id from machines where id=? for update",UUID.class,id);
            if(!r.processId().equals(jdbc.queryForObject("select process_id from machines where id=?",UUID.class,id)))throw new IllegalArgumentException("A device cannot change its owning process");
            if(jdbc.queryForObject("select count(*) from process_machine_usage where machine_id=? and completed_at is null",Integer.class,id)>0)throw new IllegalArgumentException("Device is in use");
            for(UUID tag:jdbc.queryForList("select id from nfc_tags where machine_id=? and active",UUID.class,id))nfc.unassign(tag,actor,"Device updated");
            jdbc.update("update machines set name=?,description=?,machine_type=?,version=version+1 where id=?",r.name().trim(),r.description(),type,id);
        }
        configurations.assignRegistered(uid,"MACHINE",id,actor);return machine(id);
    }
    private Map<String,Object> tag(UUID id){return one("select id,uid,name,status,active assigned,asset_type,trolley_id,station_id,process_id,machine_id,storage_location_id,version from nfc_tags where id=?",id);}
    private Map<String,Object> one(String sql,Object...args){List<Map<String,Object>> rows=jdbc.queryForList(sql,args);if(rows.isEmpty())throw new BusinessRuleException("NOT_FOUND","Requested resource was not found");return rows.getFirst();}
    private Map<String,Object> machineView(Map<String,Object> row){row.put("stationNumber",row.get("station_code"));row.put("processId",row.get("process_id"));row.put("nfcUid",row.get("nfc_uid"));row.put("type",row.get("machine_type"));return row;}
    private String norm(String value){return value.trim().toUpperCase(Locale.ROOT);}
    private static final String MACHINE_SELECT="select m.id,m.station_id,s.code station_code,m.name,m.machine_type,m.status,m.active,m.process_id,m.description,m.version,s.code station_number,(select n.uid from nfc_tags n where n.machine_id=m.id and n.active) nfc_uid from machines m join stations s on s.id=m.station_id";
    public record MachineCommand(UUID stationId,@NotBlank String name,String type,@NotNull UUID processId,String description,@Size(max=1) List<@NotBlank String> nfcUids,@JsonAlias({"tag","nfcTagId"}) String nfcUid,UUID tagId){}
    public record MachineStatus(@Pattern(regexp="AVAILABLE|IN_USE|DOWN|MAINTENANCE|INACTIVE") String status){}
    public record NfcAssignment(@NotBlank String uid,@NotBlank String assetType,@NotNull UUID assetId,@NotBlank String reason){}
    public record NfcReassignment(@NotBlank String assetType,@NotNull UUID assetId,@NotBlank String reason){}
    public record Reason(@NotBlank String reason){} public record ActiveStatus(boolean active){}
}
