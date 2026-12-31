package com.yesbee.nwtrack.production;

import com.yesbee.nwtrack.routing.RouteDerivationService;
import com.yesbee.nwtrack.shared.ActorResolver;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.*;
import java.nio.charset.StandardCharsets;
import java.math.BigDecimal;
import com.yesbee.nwtrack.shared.ApiPage;
import com.yesbee.nwtrack.shared.Pages;
import com.yesbee.nwtrack.shared.LotStatusFilter;
import org.springframework.util.MultiValueMap;
import com.yesbee.nwtrack.auth.AccessPolicy;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

@RestController @RequestMapping("/api/v1") @Tag(name="Styles and Lots")
public class ProductionController {
    private final LotLifecycleService lifecycle;private final LotTrolleyService trolleyMappings;private final ProductionService service;private final JdbcTemplate jdbc;private final ActorResolver actors;private final StyleRevisionService revisions;private final AccessPolicy access;private final StyleFileService styleFiles;
    public ProductionController(LotLifecycleService lifecycle,LotTrolleyService trolleyMappings,ProductionService service,JdbcTemplate jdbc,ActorResolver actors,StyleRevisionService revisions,AccessPolicy access,StyleFileService styleFiles){this.lifecycle=lifecycle;this.trolleyMappings=trolleyMappings;this.service=service;this.jdbc=jdbc;this.actors=actors;this.revisions=revisions;this.access=access;this.styleFiles=styleFiles;}
    @PostMapping("/styles") @PreAuthorize("isAuthenticated()") @org.springframework.transaction.annotation.Transactional public Map<String,Object> createStyle(@Valid @RequestBody StyleCommand r,@AuthenticationPrincipal Jwt jwt){
        List<UUID> ids=StyleProcessStep.ids(r.processIds(),r.processes());
        if(access.ownStylesOnly()&&(ids==null||ids.isEmpty()))throw new IllegalArgumentException("New Style requires at least one process in the create request");
        validateProcesses(ids);UUID id=service.createConfiguredStyle(r.styleNumber(),r.description(),actors.id(jwt),ids,r.lotCount(),null);service.setStepDurations(id,r.processes());service.configureAllocation(id,r.quantityUnit(),r.allocation());
        if(r.allocation()==null&&r.quantity()!=null){LotAllocationService.quantity(r.quantity(),r.quantityUnit(),false);jdbc.update("update styles set lot_quantity=? where id=?",r.quantity(),id);}return style(id);
    }
    @GetMapping("/styles") public ApiPage<Map<String,Object>> styles(){return Pages.query(jdbc,"select s.id,s.style_number,s.description,s.status,s.released_at,s.created_at,s.created_by,s.lot_count,s.lot_quantity,s.quantity_unit,s.lot_allocation,s.version,coalesce((select sum(l.quantity) from lots l where l.style_id=s.id),0) total_quantity from styles s where "+access.stylePredicate("s")+" order by s.created_at desc,s.id");}
    @GetMapping("/styles/{id}") public Map<String,Object> style(@PathVariable UUID id){return jdbc.queryForMap("""
        select s.id,s.style_number,s.description,s.status,s.released_at,s.created_at,s.created_by,
         s.lot_count,s.lot_quantity,s.quantity_unit,s.lot_allocation,s.version,
         coalesce((select sum(l.quantity) from lots l where l.style_id=s.id),0) total_quantity
        from styles s where s.id=?
        """,id);}
    @PostMapping(value="/styles/{id}/files",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("isAuthenticated()")
    public Map<String,Object> uploadStyleFile(@PathVariable UUID id,@RequestPart("file") MultipartFile file,
                                               @AuthenticationPrincipal Jwt jwt){
        access.style(id);
        return styleFiles.upload(id,file,actors.id(jwt));
    }
    @GetMapping("/styles/{id}/files")
    public List<Map<String,Object>> styleFiles(@PathVariable UUID id){
        access.style(id);
        return styleFiles.list(id);
    }
    @GetMapping("/styles/{id}/files/{fileId}")
    public ResponseEntity<Resource> downloadStyleFile(@PathVariable UUID id,@PathVariable UUID fileId){
        access.style(id);
        StyleFileService.Download file=styleFiles.download(id,fileId);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(file.contentType()))
                .contentLength(file.size())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(file.filename(), StandardCharsets.UTF_8).build().toString())
                .body(file.resource());
    }
    @PutMapping("/styles/{id}") @PreAuthorize("isAuthenticated()")
    @org.springframework.transaction.annotation.Transactional public Map<String,Object> updateDraft(@PathVariable UUID id,@Valid @RequestBody DraftStyleCommand r){
        List<UUID> ids=StyleProcessStep.ids(r.processIds(),r.processes());if(ids==null||ids.isEmpty())throw new IllegalArgumentException("A recipe requires at least one process");validateProcesses(ids);
        service.updateDraft(id,r.description(),ids,r.lotCount()==null?0:r.lotCount(),null);service.setStepDurations(id,r.processes());service.clearAllocation(id);service.configureAllocation(id,r.quantityUnit(),r.allocation());
        if(r.allocation()==null&&r.quantity()!=null){String unit=jdbc.queryForObject("select quantity_unit from styles where id=?",String.class,id);LotAllocationService.quantity(r.quantity(),unit,false);jdbc.update("update styles set lot_quantity=? where id=?",r.quantity(),id);}
        return style(id);
    }
    @PutMapping("/styles/{id}/processes") @PreAuthorize("isAuthenticated()") public List<RouteDerivationService.RouteEntry> processes(@PathVariable UUID id,@RequestBody @NotEmpty List<UUID> processIds){validateProcesses(processIds);service.setProcesses(id,processIds);return service.derive(id);}
    @GetMapping("/styles/{id}/derived-route") public List<RouteDerivationService.RouteEntry> route(@PathVariable UUID id){return service.derive(id);}
    @PostMapping("/styles/{id}/release") @PreAuthorize("isAuthenticated()") public Map<String,Object> release(@PathVariable UUID id,@AuthenticationPrincipal Jwt jwt){service.release(id,actors.id(jwt));return style(id);}
    @PostMapping("/styles/{id}/revisions/unstarted") @PreAuthorize("isAuthenticated()") public StyleRevisionService.RevisionResult reviseUnstarted(@PathVariable UUID id,@Valid @RequestBody StyleRevisionCommand r,@AuthenticationPrincipal Jwt jwt){List<UUID> ids=StyleProcessStep.ids(r.processIds(),r.processes());if(ids==null||ids.isEmpty())throw new IllegalArgumentException("A recipe requires at least one process");validateProcesses(ids);return revisions.reviseWithSteps(id,r.description(),ids,r.quantity(),r.reason(),StyleRevisionService.Scope.UNSTARTED,actors.id(jwt),jwt.getClaimAsStringList("roles").getFirst(),r.processes());}
    @PostMapping("/styles/{id}/revisions/in-progress") @PreAuthorize("isAuthenticated()") public StyleRevisionService.RevisionResult reviseInProgress(@PathVariable UUID id,@Valid @RequestBody StyleRevisionCommand r,@AuthenticationPrincipal Jwt jwt){List<UUID> ids=StyleProcessStep.ids(r.processIds(),r.processes());if(ids==null||ids.isEmpty())throw new IllegalArgumentException("A recipe requires at least one process");validateProcesses(ids);return revisions.reviseWithSteps(id,r.description(),ids,r.quantity(),r.reason(),StyleRevisionService.Scope.ALL_IN_PROGRESS,actors.id(jwt),jwt.getClaimAsStringList("roles").getFirst(),r.processes());}
    @GetMapping("/styles/{id}/revisions") public ApiPage<Map<String,Object>> revisions(@PathVariable UUID id){return Pages.query(jdbc,"select id,revision_no,actor_id,actor_role,reason,affected_lot_count,created_at from style_revisions where style_id=? order by revision_no",id);}
    @PostMapping("/styles/{id}/lots") @PreAuthorize("isAuthenticated()") public Map<String,Object> createLot(@PathVariable UUID id,@Valid @RequestBody LotCommand r,@AuthenticationPrincipal Jwt jwt){var ids=r.allocation()!=null?service.createAllocatedLots(id,r.allocation(),actors.id(jwt)):service.createLotsDecimal(id,r.lotCount()==null?1:r.lotCount(),r.quantity(),actors.id(jwt));return Map.of("createdCount",ids.size(),"items",ids.stream().map(this::lot).toList());}
    @GetMapping("/styles/{id}/lots") public ApiPage<Map<String,Object>> lots(@PathVariable UUID id,@RequestParam MultiValueMap<String,String> parameters){
        return filteredLots(id,parameters.get("status"));
    }
    @GetMapping("/lots") public ApiPage<Map<String,Object>> allLots(@RequestParam MultiValueMap<String,String> parameters){
        return filteredLots(null,parameters.get("status"));
    }
    private ApiPage<Map<String,Object>> filteredLots(UUID styleId,List<String> statuses){
        LotStatusFilter filter=LotStatusFilter.parse(statuses);
        List<Object> args=new ArrayList<>();
        if(styleId!=null)args.add(styleId);
        args.addAll(filter.values());
        return Pages.query(jdbc,LOT_SELECT+" where "+(styleId==null?"":"l.style_id=? and ")
                +access.lotPredicate("l.id")+" and "+filter.predicate("l.status")+" order by l.created_at,l.id",args.toArray());
    }
    @GetMapping("/lots/{id}") public Map<String,Object> lot(@PathVariable UUID id){return jdbc.queryForMap(LOT_SELECT+" where l.id=?",id);}
    @PutMapping("/lots/{id}") public Map<String,Object> updateLot(@PathVariable UUID id,@Valid @RequestBody LotUpdate r,@AuthenticationPrincipal Jwt jwt){service.updateLotQuantityDecimal(id,r.quantity(),r.reason(),actors.id(jwt));return lot(id);}
    @GetMapping("/lots/{id}/timeline") public ApiPage<Map<String,Object>> timeline(@PathVariable UUID id){return Pages.query(jdbc,"select location_type,location_id,actor_id,occurred_at,detail from lot_location_events where lot_id=? order by occurred_at,id",id);}
    @PostMapping("/lots/{id}/cancel") @PreAuthorize("isAuthenticated()") public Map<String,Object> cancel(@PathVariable UUID id,@Valid @RequestBody ReasonCommand r,@AuthenticationPrincipal Jwt jwt){lifecycle.require(id,"cancel");service.cancelLot(id,r.reason(),actors.id(jwt));return lot(id);}
    @PutMapping("/lots/{id}/trolley") public Map<String,Object> assignTrolley(@PathVariable UUID id,@Valid @RequestBody TrolleyMapping r,@AuthenticationPrincipal Jwt jwt){trolleyMappings.assign(id,r.trolleyId(),actors.id(jwt),access.styleConfigurator());return lot(id);}
    @DeleteMapping("/lots/{id}/trolley") public Map<String,Object> unassignTrolley(@PathVariable UUID id,@AuthenticationPrincipal Jwt jwt){trolleyMappings.unassign(id,actors.id(jwt));return lot(id);}
    public record TrolleyMapping(@NotNull UUID trolleyId){}
    public record LotUpdate(@NotNull @Positive BigDecimal quantity,@NotBlank @Size(max=500) String reason){}
    private static final String LOT_SELECT="select l.id,l.style_id,s.style_number,l.lot_number,l.quantity,l.original_quantity,l.quantity_unit,l.group_id,(select reference from lot_production_groups where id=l.group_id) group_reference,l.status,l.current_route_sequence,l.current_location_type,l.current_location_id,(select sl.code from storage_locations sl where l.current_location_type='STORAGE' and sl.id=l.current_location_id) storage_unit_code,(l.status in ('READY','DISPATCHED') and not exists(select 1 from station_visits initial_sv where initial_sv.lot_id=l.id and initial_sv.received_at is not null)) preparation_stage,l.created_at,l.completed_at,l.cancelled_at,l.cancellation_reason,greatest(0,extract(epoch from coalesce(l.completed_at,l.cancelled_at,now())-l.created_at)::bigint) total_duration_seconds,l.waiting_started_at,l.waiting_duration_seconds+case when l.waiting_started_at is not null then greatest(0,extract(epoch from now()-l.waiting_started_at)::bigint) else 0 end waiting_duration_seconds,l.version,(select a.trolley_id from lot_trolley_assignments a where a.lot_id=l.id and a.released_at is null) trolley_id,(select t.code from lot_trolley_assignments a join trolleys t on t.id=a.trolley_id where a.lot_id=l.id and a.released_at is null) trolley_code from lots l join styles s on s.id=l.style_id";
    private void validateProcesses(List<UUID> ids){
        if(ids==null)return;
        if(ids.contains(null))throw new IllegalArgumentException("Process IDs must be non-null");
        for(UUID process:ids){
            jdbc.queryForObject("select p.id from processes p join stations s on s.id=p.station_id where p.id=? and p.active and s.active",UUID.class,process);
            if(!access.styleConfigurator())access.readProcess(process);
        }
    }
    public record StyleCommand(@NotBlank String styleNumber,String description,List<@NotNull UUID> processIds,List<@Valid StyleProcessStep> processes,@Min(0) @Max(1000) Integer lotCount,@Positive BigDecimal quantity,String quantityUnit,LotAllocationService.Request allocation){}
    public record DraftStyleCommand(@Size(max=500) String description,List<@NotNull UUID> processIds,List<@Valid StyleProcessStep> processes,@Min(0) @Max(1000) Integer lotCount,@Positive BigDecimal quantity,String quantityUnit,LotAllocationService.Request allocation){}
    public record LotCommand(@Min(1) @Max(1000) Integer lotCount,@Positive BigDecimal quantity,LotAllocationService.Request allocation){} public record ReasonCommand(@NotBlank String reason){} public record StyleRevisionCommand(String description,List<@NotNull UUID> processIds,List<@Valid StyleProcessStep> processes,@Positive BigDecimal quantity,@NotBlank String reason){}
}
