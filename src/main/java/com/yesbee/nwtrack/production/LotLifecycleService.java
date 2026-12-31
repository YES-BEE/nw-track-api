package com.yesbee.nwtrack.production;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yesbee.nwtrack.auth.AccessPolicy;
import com.yesbee.nwtrack.shared.BusinessRuleException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.util.*;

/** Portal-only administration; cancelling never implies physical removal. */
@Service
public class LotLifecycleService {
    private final JdbcTemplate jdbc;
    private final AccessPolicy access;
    private final ObjectMapper json;
    public LotLifecycleService(JdbcTemplate jdbc,AccessPolicy access,ObjectMapper json){this.jdbc=jdbc;this.access=access;this.json=json;}
    private static final Set<String> MANAGERS=Set.of("NW","ADMIN_IT","PRODUCTION_MANAGER");
    public Map<String,Boolean> permissions(UUID lot){
        String role=access.role(); UUID actor=access.actor();
        boolean portal="PC".equals(access.clientType()), manager=MANAGERS.contains(role);
        boolean owner="STYLE_CONFIGURATOR".equals(role)&&Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from lots l join styles s on s.id=l.style_id where l.id=? and s.created_by=?)",Boolean.class,lot,actor));
        boolean zero=Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from lots l left join lot_cancellations c on c.lot_id=l.id and c.resumed_at is null where l.id=? and coalesce(c.previous_status,l.status)='READY')",Boolean.class,lot));
        boolean assigned="PROCESS_MANAGER".equals(role)&&!zero&&Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from lots l join lot_route_entries lr on lr.lot_id=l.id and lr.sequence_no=l.current_route_sequence join station_visits sv on sv.lot_route_entry_id=lr.id join process_executions pe on pe.station_visit_id=sv.id join effective_user_process_assignments a on a.process_id=pe.process_id join processes p on p.id=pe.process_id join stations s on s.id=p.station_id where l.id=? and a.user_id=? and p.active and s.active)",Boolean.class,lot,actor));
        return Map.of("cancel",portal&&(manager||owner),"resume",portal&&manager,"confirmRemoval",portal&&(manager||(owner&&zero)||assigned));
    }
    public void require(UUID lot,String action){access.lot(lot);if(!permissions(lot).getOrDefault(action,false))throw new AccessDeniedException("This Portal lot action is not allowed for your role or current assignment");}
    public List<Map<String,Object>> resources(UUID lot){return jdbc.queryForList("""
        select t.id,'TROLLEY' type,t.code name from lot_trolley_assignments a join trolleys t on t.id=a.trolley_id where a.lot_id=? and a.released_at is null
        union all select s.id,'STORAGE',s.code from storage_occupancies o join storage_locations s on s.id=o.storage_location_id where o.lot_id=? and o.retrieved_at is null
        union all select m.id,'MACHINE',m.name from process_machine_usage u join machines m on m.id=u.machine_id join process_executions pe on pe.id=u.process_execution_id join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=? and u.completed_at is null
        order by type,name,id
        """,lot,lot,lot);}
    private static final String LOCATION_UNKNOWN="The physical location is not recorded or its allocation has changed. Resume is blocked until a reliable physical location is recorded.";
    /** Recorded allocations are physical evidence; a planned destination is not an arrival. */
    private Map<String,Object> recordedLocation(UUID lot,Map<String,Object> row,Map<String,Object> cancellation){
        Object type=row.get("current_location_type"),id=row.get("current_location_id");
        if(id!=null&&("PROCESS_AREA".equals(type))){
            var stations=jdbc.queryForList("select id,name from stations where id=?",id);
            if(!stations.isEmpty())return Map.of("known",true,"type","PROCESS_AREA","id",id,"name",stations.getFirst().get("name"));
        }
        if(id!=null&&Set.of("TROLLEY","STORAGE").contains(String.valueOf(type))){
            for(var resource:resources(lot))if(id.equals(resource.get("id"))&&type.equals(resource.get("type")))
                return Map.of("known",true,"type",type,"id",id,"name",resource.get("name"));
        }
        // A never-loaded preparation lot is at Station 0. Never use the incoming route station.
        if(type==null&&id==null&&cancellation!=null&&"READY".equals(cancellation.get("previous_status"))&&neverAccepted(lot)){
            var stations=jdbc.queryForList("select id,name from stations where is_station_zero and active");
            if(stations.size()==1)return Map.of("known",true,"type","PROCESS_AREA","id",stations.getFirst().get("id"),"name",stations.getFirst().get("name"));
        }
        return Map.of("known",false,"type","UNKNOWN","name","Not recorded");
    }
    private List<Map<String,Object>> template(UUID style){return jdbc.queryForList("select p.id process_id,p.station_id,p.name process_name,s.name station_name,sp.sequence_no,sp.target_duration_seconds from style_processes sp join processes p on p.id=sp.process_id join stations s on s.id=p.station_id where sp.style_id=? order by sp.sequence_no",style);}
    private List<Map<String,Object>> savedRoute(Object value){try{return json.readValue(value.toString(),new TypeReference<List<Map<String,Object>>>(){});}catch(Exception e){throw new IllegalStateException("Unreadable cancellation route",e);}}
    private boolean routeChanged(Map<String,Object> cancellation,UUID style){return !fingerprint(savedRoute(cancellation.get("route_snapshot"))).equals(fingerprint(template(style)));}
    private List<String> fingerprint(List<Map<String,Object>> route){return route.stream().map(r->r.get("process_id")+":"+r.get("station_id")+":"+r.get("target_duration_seconds")).toList();}
    private List<Map<String,Object>> activeExecutions(UUID lot){return jdbc.queryForList("select pe.id,pe.id execution_id,pe.process_id,pe.status,pe.status process_status,pe.planned_duration_seconds,pe.style_process_sequence,pe.sequence_no,pe.sequence_no process_sequence,lr.sequence_no route_sequence,pe.station_visit_id,p.name process_name,s.name station_name,sv.station_id from process_executions pe join station_visits sv on sv.id=pe.station_visit_id join lot_route_entries lr on lr.id=sv.lot_route_entry_id join processes p on p.id=pe.process_id join stations s on s.id=sv.station_id where sv.lot_id=? and not(pe.status='SKIPPED' and coalesce(pe.reason,'') like 'Superseded by Manager route revision:%') order by lr.sequence_no,pe.sequence_no",lot);}
    private Map<String,Object> open(UUID lot){var rows=jdbc.queryForList("select * from lot_cancellations where lot_id=? and resumed_at is null",lot);return rows.isEmpty()?null:rows.getFirst();}
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String,Object> administration(UUID lot){
        access.lot(lot);var row=jdbc.queryForMap("select l.*,s.version style_version from lots l join styles s on s.id=l.style_id where l.id=?",lot);
        var cancellation=open(lot);boolean changed=cancellation!=null&&routeChanged(cancellation,(UUID)row.get("style_id"));
        var result=new LinkedHashMap<String,Object>();result.put("permissions",permissions(lot));result.put("resources",resources(lot));result.put("cancellation",cancellation);result.put("lotVersion",row.get("version"));result.put("styleVersion",row.get("style_version"));result.put("routeChanged",changed);
        var remaining=new ArrayList<Map<String,Object>>();
        if(changed){try{remaining.addAll(remainingLatest(lot,(UUID)row.get("style_id")));}catch(BusinessRuleException ex){result.put("resumeBlockedReason",ex.getMessage());}}
        else for(var step:activeExecutions(lot))if(!Set.of("COMPLETED","SKIPPED").contains(step.get("status")))remaining.add(step);
        result.put("remainingRoute",remaining);result.put("completedWork",activeExecutions(lot).stream().filter(s->Set.of("COMPLETED","SKIPPED").contains(s.get("status"))).toList());
        var location=recordedLocation(lot,row,cancellation);result.put("recordedLocation",location);
        if(cancellation!=null&&!Boolean.TRUE.equals(location.get("known")))result.put("resumeBlockedReason",LOCATION_UNKNOWN);
        return result;
    }
    @Transactional public void cancel(UUID lot,String reason,UUID actor){
        reason=reason(reason);var row=jdbc.queryForMap("select * from lots where id=? for update",lot);
        if("COMPLETED".equals(row.get("status")))throw new BusinessRuleException("COMPLETED_LOT_IMMUTABLE","A completed Lot cannot be cancelled");
        if("CANCELLED".equals(row.get("status")))return;
        UUID id=UUID.randomUUID();
        jdbc.update("insert into lot_cancellations(id,lot_id,previous_status,previous_location_type,previous_location_id,route_snapshot,cancelled_by,reason) values (?,?,?,?,?,?::jsonb,?,?)",id,lot,row.get("status"),row.get("current_location_type"),row.get("current_location_id"),encode(template((UUID)row.get("style_id"))),actor,reason);
        var steps=jdbc.queryForList("select pe.id,pe.status from process_executions pe join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=? and pe.status not in ('COMPLETED','SKIPPED') for update of pe",lot);
        for(var step:steps){jdbc.update("insert into lot_cancellation_steps(cancellation_id,execution_id,previous_status) values (?,?,?)",id,step.get("id"),step.get("status"));jdbc.update("update process_executions set status='SUSPENDED',version=version+1 where id=?",step.get("id"));state((UUID)step.get("id"),step.get("status").toString(),"SUSPENDED",actor,reason);}
        jdbc.update("update lots set status='CANCELLED',waiting_duration_seconds=waiting_duration_seconds+case when status='WAITING' and waiting_started_at is not null then greatest(0,extract(epoch from now()-waiting_started_at)::bigint) else 0 end,waiting_started_at=null,cancelled_at=now(),cancellation_reason=?,version=version+1 where id=?",reason,lot);
        event(lot,"CANCELLED",actor,reason,Map.of("previousStatus",row.get("status"),"resourcesRetained",true));
    }
    @Transactional public void confirmRemoval(UUID lot,List<UUID> ids,long version,String reason,UUID actor){
        require(lot,"confirmRemoval");reason=reason(reason);var row=jdbc.queryForMap("select status,version from lots where id=? for update",lot);checkCancelled(row,version);
        if(ids==null||ids.isEmpty()||new HashSet<>(ids).size()!=ids.size())throw new IllegalArgumentException("Select the resources physically emptied");
        var available=resources(lot);if(ids.stream().anyMatch(id->available.stream().noneMatch(r->id.equals(r.get("id")))))throw new BusinessRuleException("RESOURCE_CHANGED","A selected resource is no longer allocated to this lot. Refresh before confirming");
        for(UUID id:ids.stream().sorted().toList()){
            String type=available.stream().filter(r->id.equals(r.get("id"))).findFirst().orElseThrow().get("type").toString();
            switch(type){
                case "TROLLEY"->{jdbc.queryForObject("select id from trolleys where id=? for update",UUID.class,id);jdbc.update("update lot_trolley_assignments set released_at=now(),released_by=? where lot_id=? and trolley_id=? and released_at is null",actor,lot,id);jdbc.update("update trolleys set status=case when active then 'AVAILABLE' else 'INACTIVE' end,version=version+1 where id=?",id);}
                case "STORAGE"->{jdbc.queryForObject("select id from storage_locations where id=? for update",UUID.class,id);jdbc.update("update storage_occupancies set retrieved_at=now(),retrieved_by=? where lot_id=? and storage_location_id=? and retrieved_at is null",actor,lot,id);}
                case "MACHINE"->{jdbc.queryForObject("select id from machines where id=? for update",UUID.class,id);jdbc.update("update process_machine_usage set completed_at=now(),completed_by=? where machine_id=? and completed_at is null and process_execution_id in(select pe.id from process_executions pe join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=?)",actor,id,lot);jdbc.update("update machines set status=case when not active then 'INACTIVE' when status in ('DOWN','MAINTENANCE') then status else 'AVAILABLE' end,version=version+1 where id=?",id);}
                default->throw new IllegalStateException(type);
            }
        }
        for(UUID id:ids)jdbc.update("update lots set current_location_type='REMOVED',current_location_id=null where id=? and current_location_id=?",lot,id);
        jdbc.update("update lots set version=version+1 where id=?",lot);
        event(lot,"REMOVAL_CONFIRMED",actor,reason,Map.of("resourceIds",ids,"confirmation","MANUAL_PORTAL"));
    }

    @Transactional public void resume(UUID lot,long version,long styleVersion,BigDecimal quantity,boolean confirmed,String reason,UUID actor){
        require(lot,"resume");reason=reason(reason);if(!confirmed)throw new IllegalArgumentException("Verify the recorded location, quantity and remaining route before resuming");
        // Style revisions lock the style before lots; use the same ordering.
        UUID style=jdbc.queryForObject("select style_id from lots where id=?",UUID.class,lot);
        Long currentStyleVersion=jdbc.queryForObject("select version from styles where id=? for update",Long.class,style);
        var row=jdbc.queryForMap("select * from lots where id=? for update",lot);checkCancelled(row,version);
        if(currentStyleVersion!=styleVersion)throw new BusinessRuleException("ROUTE_CHANGED","The style changed. Refresh and confirm its latest remaining route");
        BigDecimal stored=(BigDecimal)row.get("quantity");if(!Objects.equals(stored==null?null:stored.stripTrailingZeros(),quantity==null?null:quantity.stripTrailingZeros()))throw new BusinessRuleException("QUANTITY_CHANGED","Confirm the current quantity. Use Change Quantity after resuming for corrections");
        var cancellation=open(lot);if(cancellation==null)throw new BusinessRuleException("RESUME_HISTORY_UNAVAILABLE","This older cancellation has no saved workflow state and cannot be safely resumed");
        var location=recordedLocation(lot,row,cancellation);
        if(!Boolean.TRUE.equals(location.get("known")))throw new BusinessRuleException("PHYSICAL_LOCATION_UNKNOWN",LOCATION_UNKNOWN);
        var heldResources=resources(lot);
        String status=cancellation.get("previous_status").toString();
        boolean changed=routeChanged(cancellation,style);
        if(!changed&&Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from process_executions pe join station_visits sv on sv.id=pe.station_visit_id join processes p on p.id=pe.process_id join stations s on s.id=p.station_id where sv.lot_id=? and pe.status='SUSPENDED' and (not p.active or not s.active))",Boolean.class,lot)))throw new BusinessRuleException("PROCESS_INACTIVE","The remaining route contains an inactive process or station");
        if(changed&&!StyleProcessStep.retargetPending(jdbc,lot,style)){status=rebuildRemaining(lot,style,row,cancellation,actor,reason);}
        else {
            for(var step:jdbc.queryForList("select cs.* from lot_cancellation_steps cs where cancellation_id=?",cancellation.get("id"))){
                String previous=step.get("previous_status").toString(),target=previous;
                if(Set.of("IN_PROGRESS","PAUSED","BLOCKED").contains(previous)){
                    boolean machineMode="DEVICES".equals(jdbc.queryForObject("select p.nfc_mode from process_executions pe join processes p on p.id=pe.process_id where pe.id=?",String.class,step.get("execution_id")));
                    boolean held=Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from process_machine_usage where process_execution_id=? and completed_at is null)",Boolean.class,step.get("execution_id")));
                    target=machineMode&&!held?"PENDING":"IN_PROGRESS".equals(previous)?"PAUSED":previous;
                }
                jdbc.update("update process_executions set status=?,version=version+1 where id=? and status='SUSPENDED'",target,step.get("execution_id"));state((UUID)step.get("execution_id"),"SUSPENDED",target,actor,reason);
            }
            if("IN_PROCESS".equals(status)||"AT_STATION".equals(status))status="WAITING";
            boolean removed="REMOVED".equals(row.get("current_location_type"))||("IN_STORAGE".equals(status)&&resources(lot).stream().noneMatch(r->"STORAGE".equals(r.get("type"))));
            if(removed){
                if("DISPATCHED".equals(status)){int sequence=(Integer)row.get("current_route_sequence");resetIncomingVisit(lot,sequence);boolean initial=neverAccepted(lot);jdbc.update("update lots set current_route_sequence=? where id=?",initial?sequence:sequence-1,lot);status=initial?"READY":"READY_FOR_DISPATCH";}
                else if(!"READY".equals(status)&&!"READY_FOR_DISPATCH".equals(status))status="WAITING";
                UUID station="READY".equals(status)?zeroStation():currentStation(lot);
                jdbc.update("update lots set current_location_type='PROCESS_AREA',current_location_id=? where id=?",station,lot);
            }
        }
        jdbc.update("update lots set status=?,waiting_started_at=case when ?='WAITING' then coalesce(waiting_started_at,now()) else null end,cancelled_at=null,cancellation_reason=null,version=version+1 where id=?",status,status,lot);
        jdbc.update("update lot_cancellations set resumed_at=now(),resumed_by=?,resume_reason=? where id=?",actor,reason,cancellation.get("id"));
        jdbc.update("update styles set status='IN_PRODUCTION',version=version+1 where id=? and status='COMPLETED'",style);
        event(lot,"PRODUCTION_RESUMED",actor,reason,Map.of("locationConfirmed",true,"recordedLocation",location,"resourcesConfirmed",heldResources,"quantityConfirmed",quantity==null?"Not recorded":quantity,"routeUpdated",changed,"restoredStatus",status));
    }
    private boolean neverAccepted(UUID lot){return Boolean.TRUE.equals(jdbc.queryForObject("select not exists(select 1 from station_visits where lot_id=? and received_at is not null)",Boolean.class,lot));}
    private UUID zeroStation(){return jdbc.queryForObject("select id from stations where is_station_zero and active",UUID.class);}
    private UUID currentStation(UUID lot){return jdbc.queryForObject("select station_id from lot_route_entries where lot_id=? and sequence_no=(select current_route_sequence from lots where id=?)",UUID.class,lot,lot);}
    private void resetIncomingVisit(UUID lot,int seq){jdbc.update("update station_visits set status='EXPECTED',dispatched_at=null,version=version+1 where lot_id=? and lot_route_entry_id=(select id from lot_route_entries where lot_id=? and sequence_no=?)",lot,lot,seq);jdbc.update("update lot_route_entries set status='EXPECTED' where lot_id=? and sequence_no=?",lot,seq);}
    // Match completed occurrences in order, rather than treating every repetition of a process as done.
    private List<Map<String,Object>> remainingLatest(UUID lot,UUID style){
        var latest=template(style);var done=activeExecutions(lot).stream().filter(s->Set.of("COMPLETED","SKIPPED").contains(s.get("status"))).toList();int cursor=0;
        for(var completed:done){if(cursor>=latest.size()||!latest.get(cursor).get("process_id").toString().equals(completed.get("process_id").toString()))throw new BusinessRuleException("COMPLETED_ROUTE_CONFLICT","The latest recipe changes completed work. Review the recipe before resuming this lot");cursor++;}
        return latest.subList(cursor,latest.size());
    }
    private String rebuildRemaining(UUID lot,UUID style,Map<String,Object> row,Map<String,Object> cancellation,UUID actor,String reason){
        if("DISPATCHED".equals(cancellation.get("previous_status"))&&!"REMOVED".equals(row.get("current_location_type")))throw new BusinessRuleException("TRANSIT_ROUTE_REVIEW_REQUIRED","Confirm removal and return the lot to its last accepted station (Station 0 before first acceptance) before applying a changed route");
        var remaining=remainingLatest(lot,style);if(remaining.isEmpty())throw new BusinessRuleException("NO_PENDING_ROUTE","The latest recipe has no remaining work");
        if(resources(lot).stream().anyMatch(r->"MACHINE".equals(r.get("type"))))throw new BusinessRuleException("MACHINE_REMOVAL_REQUIRED","Confirm physical machine removal before applying a changed remaining route");
        for(var step:remaining)if(!Boolean.TRUE.equals(jdbc.queryForObject("select p.active and s.active from processes p join stations s on s.id=p.station_id where p.id=?",Boolean.class,step.get("process_id"))))throw new BusinessRuleException("PROCESS_INACTIVE","The remaining route contains an inactive process or station");
        var before=activeExecutions(lot);
        jdbc.update("update process_executions set status='SKIPPED',completed_at=null,reason=?,version=version+1 where station_visit_id in(select id from station_visits where lot_id=?) and status='SUSPENDED'","Superseded by Manager route revision: "+reason,lot);
        int seq=jdbc.queryForObject("select coalesce(max(sequence_no),0)+1 from lot_route_entries where lot_id=?",Integer.class,lot),first=seq;
        UUID station=null,visit=null;int local=0;
        for(var step:remaining){UUID next=(UUID)step.get("station_id");if(!next.equals(station)){station=next;UUID route=UUID.randomUUID();visit=UUID.randomUUID();jdbc.update("insert into lot_route_entries(id,lot_id,station_id,sequence_no,status) values (?,?,?,?,'EXPECTED')",route,lot,station,seq++);jdbc.update("insert into station_visits(id,lot_id,lot_route_entry_id,station_id,status) values (?,?,?,?,'EXPECTED')",visit,lot,route,station);local=0;}jdbc.update("insert into process_executions(id,station_visit_id,process_id,sequence_no,status,style_process_sequence,planned_duration_seconds) values (?,?,?,?,'PENDING',?,?)",UUID.randomUUID(),visit,step.get("process_id"),++local,step.get("sequence_no"),step.get("target_duration_seconds"));}
        boolean initial=neverAccepted(lot);
        UUID firstStation=(UUID)remaining.getFirst().get("station_id"),physical=initial?zeroStation():"DISPATCHED".equals(cancellation.get("previous_status"))?jdbc.queryForObject("select station_id from station_visits where lot_id=? and received_at is not null order by received_at desc limit 1",UUID.class,lot):currentStation(lot);
        boolean arrived=!Set.of("READY","DISPATCHED").contains(cancellation.get("previous_status"))&&physical.equals(firstStation);
        if(arrived){jdbc.update("update station_visits set status='RECEIVED',received_at=now(),received_by=? where lot_id=? and lot_route_entry_id=(select id from lot_route_entries where lot_id=? and sequence_no=?)",actor,lot,lot,first);jdbc.update("update lot_route_entries set status='RECEIVED' where lot_id=? and sequence_no=?",lot,first);jdbc.update("update lots set current_route_sequence=? where id=?",first,lot);}
        else if(initial)jdbc.update("update lots set current_route_sequence=? where id=?",first,lot);
        else {
            // Keep the actual source visit current until dispatch; do not point at an old future visit.
            jdbc.update("update station_visits set status='READY_FOR_DISPATCH',version=version+1 where lot_id=? and lot_route_entry_id=(select id from lot_route_entries where lot_id=? and sequence_no=?)",lot,lot,row.get("current_route_sequence"));
            jdbc.update("update lot_route_entries set status='READY_FOR_DISPATCH' where lot_id=? and sequence_no=?",lot,row.get("current_route_sequence"));
        }
        if("REMOVED".equals(row.get("current_location_type")))jdbc.update("update lots set current_location_type='PROCESS_AREA',current_location_id=? where id=?",physical,lot);
        var revisions=jdbc.queryForList("select id from style_revisions where style_id=? order by revision_no desc limit 1",style);
        if(!revisions.isEmpty()){int number=jdbc.queryForObject("select coalesce(max(revision_no),0)+1 from lot_route_revisions where lot_id=?",Integer.class,lot);jdbc.update("insert into lot_route_revisions(style_revision_id,lot_id,revision_no,before_snapshot,after_snapshot) values (?,?,?,?::jsonb,?::jsonb)",revisions.getFirst().get("id"),lot,number,encode(before),encode(activeExecutions(lot)));}
        if(arrived&&"STORAGE".equals(row.get("current_location_type")))return "IN_STORAGE";
        return arrived?"WAITING":initial?"READY":"READY_FOR_DISPATCH";
    }
    private void checkCancelled(Map<String,Object> row,long version){if(!"CANCELLED".equals(row.get("status")))throw new BusinessRuleException("LOT_NOT_CANCELLED","This lot is no longer cancelled");if(((Number)row.get("version")).longValue()!=version)throw new BusinessRuleException("LOT_CHANGED","The lot changed. Refresh before continuing");}
    private String reason(String reason){if(reason==null||reason.isBlank()||reason.trim().length()>500)throw new IllegalArgumentException("A reason of at most 500 characters is required");return reason.trim();}
    private String encode(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
    private void state(UUID execution,String from,String to,UUID actor,String reason){jdbc.update("insert into process_state_events(process_execution_id,from_status,to_status,actor_id,reason) values (?,?,?,?,?)",execution,from,to,actor,reason);}
    private void event(UUID lot,String type,UUID actor,String reason,Map<String,Object> detail){var data=new LinkedHashMap<String,Object>(detail);data.put("reason",reason);jdbc.update("insert into lot_journey_events(lot_id,event_type,actor_id,detail) values (?,?,?,?::jsonb)",lot,type,actor,encode(data));jdbc.update("insert into audit_log(actor_id,action,object_type,object_id,outcome,reason,detail) values (?,?,'LOT',?,'SUCCESS',?,?::jsonb)",actor,type,lot,reason,encode(data));}
}
