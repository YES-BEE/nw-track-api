package com.yesbee.nwtrack.production;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yesbee.nwtrack.auth.AccessPolicy;
import com.yesbee.nwtrack.workflow.LotProgressSql;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;

/** One read-only projection of recorded facts, shared by Portal and PAD. */
@Service
public class LotJourneyService {
 private final JdbcTemplate jdbc;private final AccessPolicy access;private final ObjectMapper json;
 public LotJourneyService(JdbcTemplate jdbc,AccessPolicy access,ObjectMapper json){this.jdbc=jdbc;this.access=access;this.json=json;}
 public record Event(String id,String type,OffsetDateTime occurredAt,String actor,UUID visitId,UUID executionId,String station,String process,String resource,String fromLocation,String toLocation,String reason,Map<String,Object> detail) {}
 public record Interval(String category,OffsetDateTime from,OffsetDateTime to,long seconds,boolean running,String startEventId,String endEventId) {}
 public record Timing(OffsetDateTime asOf,Long cycleSeconds,long recordedElapsedSeconds,long measuredSeconds,long unmeasuredSeconds,Map<String,Long> categories,List<Interval> intervals,boolean finalUnloadingRecorded,List<String> missingEvents) {}
 public record Journey(Map<String,Object> summary,List<Map<String,Object>> route,List<Map<String,Object>> removedSteps,List<Map<String,Object>> visits,List<Event> events,Timing timing,List<Map<String,Object>> groupLots,List<Map<String,Object>> quality,boolean qualityAvailable) {}
 private static Map<String,Object> fields(Object... values){var map=new LinkedHashMap<String,Object>();for(int i=0;i<values.length;i+=2)map.put((String)values[i],values[i+1]);return map;}
 private UUID uuid(Object value){return value==null?null:value instanceof UUID id?id:UUID.fromString(value.toString());}
 private OffsetDateTime time(Object value){return value==null?null:value instanceof OffsetDateTime at?at:value instanceof java.sql.Timestamp stamp?stamp.toInstant().atOffset(ZoneOffset.UTC):OffsetDateTime.parse(value.toString());}
 private String string(Object value){return value==null?null:value.toString();}
 private Map<String,Object> detail(Object value){if(value==null)return Map.of();try{return json.readValue(value.toString(),new TypeReference<Map<String,Object>>(){});}catch(Exception ex){throw new IllegalStateException("Unreadable recorded journey detail",ex);}}
 private Event event(String source,Map<String,Object> row,String type,OffsetDateTime at,UUID visit,UUID execution,String station,String process,String resource,String from,String to,Map<String,Object> detail){
  return new Event(source+":"+row.get("id")+":"+type,type,at,Objects.requireNonNullElse(string(row.get("actor_name")),"Not recorded"),visit,execution,station,process,resource,from,to,string(row.get("reason"))==null?string(detail.get("reason")):string(row.get("reason")),detail);
 }
 @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
 public Journey journey(UUID lot){
  access.lot(lot);OffsetDateTime now=jdbc.queryForObject("select transaction_timestamp()",OffsetDateTime.class);
  var summary=jdbc.queryForMap("select l.*,s.style_number,s.description style_name,g.reference group_reference,"+
   "coalesce((select max(revision_no) from lot_route_revisions where lot_id=l.id),0) revision,"+LotProgressSql.columns(true)+
   " from lots l join styles s on s.id=l.style_id left join lot_production_groups g on g.id=l.group_id "+LotProgressSql.JOIN+" where l.id=?",lot);
  var visits=jdbc.queryForList("select sv.id,sv.station_id,s.code station_code,s.name station_name,lr.sequence_no,sv.status,sv.dispatched_at,sv.received_at,sv.completed_at from station_visits sv join lot_route_entries lr on lr.id=sv.lot_route_entry_id join stations s on s.id=sv.station_id where sv.lot_id=? order by lr.sequence_no,sv.id",lot);
  var route=jdbc.queryForList("select pe.id,sv.id visit_id,s.code station_code,s.name station_name,lr.sequence_no visit_sequence,pe.sequence_no process_sequence,p.id process_id,p.code process_code,p.name process_name,p.quality,pe.status,pe.planned_duration_seconds,pe.started_at,pe.completed_at from station_visits sv join lot_route_entries lr on lr.id=sv.lot_route_entry_id join stations s on s.id=sv.station_id join process_executions pe on pe.station_visit_id=sv.id join processes p on p.id=pe.process_id where sv.lot_id=? and not(pe.status='SKIPPED' and coalesce(pe.reason,'') like 'Superseded by Manager route revision:%') order by lr.sequence_no,pe.sequence_no,pe.id",lot);
  var events=new ArrayList<Event>();
  var recorded=jdbc.queryForList("select e.*,u.display_name actor_name,s.name station_name from lot_journey_events e left join users u on u.id=e.actor_id left join station_visits sv on sv.id=e.station_visit_id left join stations s on s.id=sv.station_id where e.lot_id=? order by e.occurred_at,e.id",lot);
  Set<String> captured=new HashSet<>();
  for(var row:recorded){String type=string(row.get("event_type"));UUID visit=uuid(row.get("station_visit_id"));captured.add(type+":"+visit);var data=detail(row.get("detail"));
   events.add(event("recorded",row,type,time(row.get("occurred_at")),visit,uuid(row.get("process_execution_id")),string(row.get("station_name")),null,string(data.get("resource")),string(data.get("from")),string(data.get("to")),data));}
  for(var visit:visits){UUID id=uuid(visit.get("id"));String station=string(visit.get("station_name"));
   if(visit.get("dispatched_at")!=null&&!captured.contains("DISPATCHED:"+id))events.add(event("visit",visit,"DISPATCHED",time(visit.get("dispatched_at")),id,null,station,null,null,null,null,Map.of("actorNotRecorded",true)));
   if(visit.get("received_at")!=null&&!captured.contains("RECEIVED_AND_PLACED:"+id)){
    var rows=jdbc.queryForList("select u.display_name actor_name from station_visits sv left join users u on u.id=sv.received_by where sv.id=?",id);visit.put("actor_name",rows.getFirst().get("actor_name"));
    events.add(event("visit",visit,"RECEIVED_COMBINED",time(visit.get("received_at")),id,null,station,null,null,null,station,Map.of("separateAcceptanceAndArrival",false)));}
  }
  for(var row:jdbc.queryForList("select e.*,u.display_name actor_name,pe.station_visit_id,pe.process_id,p.name process_name,s.name station_name from process_state_events e join process_executions pe on pe.id=e.process_execution_id join processes p on p.id=pe.process_id join station_visits sv on sv.id=pe.station_visit_id join stations s on s.id=sv.station_id left join users u on u.id=e.actor_id where sv.lot_id=?",lot)){
   String state=string(row.get("to_status")),from=string(row.get("from_status"));
   String type=switch(state){case "IN_PROGRESS"->"PAUSED".equals(from)||"BLOCKED".equals(from)?"PROCESS_RESUMED":"PROCESS_STARTED";case "COMPLETED"->"PROCESS_FINISHED";case "PAUSED"->"PROCESS_PAUSED";case "BLOCKED"->"PROCESS_BLOCKED";case "SKIPPED"->string(row.get("reason"))!=null&&string(row.get("reason")).startsWith("Superseded by Manager route revision:")?"RECIPE_STEP_REMOVED":"PROCESS_SKIPPED";default->"PROCESS_STATE_CHANGED";};
   events.add(event("process",row,type,time(row.get("occurred_at")),uuid(row.get("station_visit_id")),uuid(row.get("process_execution_id")),string(row.get("station_name")),string(row.get("process_name")),null,null,null,fields("fromStatus",from,"toStatus",state)));}
  for(var row:jdbc.queryForList("select a.*,t.code resource_code,u.display_name actor_name from lot_trolley_assignments a join trolleys t on t.id=a.trolley_id left join users u on u.id=a.linked_by where a.lot_id=?",lot)){
   events.add(event("trolley",row,"TROLLEY_LINKED",time(row.get("linked_at")),null,null,null,null,string(row.get("resource_code")),string(row.get("previous_location_type")),"Trolley "+row.get("resource_code"),Map.of()));
   if(row.get("released_at")!=null){row.put("actor_name",actor(row.get("released_by")));events.add(event("trolley",row,"TROLLEY_RELEASED",time(row.get("released_at")),null,null,null,null,string(row.get("resource_code")),"Trolley "+row.get("resource_code"),null,Map.of()));}}
  for(var row:jdbc.queryForList("select o.*,s.name station_name,sl.code resource_code,u.display_name actor_name from storage_occupancies o join stations s on s.id=o.station_id join storage_locations sl on sl.id=o.storage_location_id left join users u on u.id=o.stored_by where o.lot_id=?",lot)){
   events.add(event("storage",row,"STORAGE_IN",time(row.get("stored_at")),null,null,string(row.get("station_name")),null,string(row.get("resource_code")),null,"Storage "+row.get("resource_code"),Map.of()));
   if(row.get("retrieved_at")!=null){row.put("actor_name",actor(row.get("retrieved_by")));events.add(event("storage",row,"STORAGE_OUT",time(row.get("retrieved_at")),null,null,string(row.get("station_name")),null,string(row.get("resource_code")),"Storage "+row.get("resource_code"),null,Map.of()));}}
  for(var row:jdbc.queryForList("select m.*,mc.name resource_name,pe.station_visit_id,p.name process_name,s.name station_name,u.display_name actor_name from process_machine_usage m join machines mc on mc.id=m.machine_id join process_executions pe on pe.id=m.process_execution_id join processes p on p.id=pe.process_id join station_visits sv on sv.id=pe.station_visit_id join stations s on s.id=sv.station_id left join users u on u.id=m.started_by where sv.lot_id=?",lot)){
   events.add(event("machine",row,"MACHINE_STARTED",time(row.get("started_at")),uuid(row.get("station_visit_id")),uuid(row.get("process_execution_id")),string(row.get("station_name")),string(row.get("process_name")),string(row.get("resource_name")),null,null,Map.of()));
   if(row.get("completed_at")!=null){row.put("actor_name",actor(row.get("completed_by")));events.add(event("machine",row,"MACHINE_RELEASED",time(row.get("completed_at")),uuid(row.get("station_visit_id")),uuid(row.get("process_execution_id")),string(row.get("station_name")),string(row.get("process_name")),string(row.get("resource_name")),null,null,Map.of()));}}
  for(var row:jdbc.queryForList("select q.*,u.display_name actor_name from lot_quantity_changes q left join users u on u.id=q.actor_id where q.lot_id=?",lot))events.add(event("quantity",row,"QUANTITY_CHANGED",time(row.get("changed_at")),null,null,null,null,null,null,null,fields("before",row.get("old_quantity"),"after",row.get("new_quantity"),"unit",summary.get("quantity_unit"))));
  for(var row:jdbc.queryForList("select r.*,s.reason,s.created_at revision_at,u.display_name actor_name from lot_route_revisions r join style_revisions s on s.id=r.style_revision_id left join users u on u.id=s.actor_id where r.lot_id=?",lot))events.add(event("revision",row,"RECIPE_REVISED",time(row.get("revision_at")),null,null,null,null,null,null,null,fields("revision",row.get("revision_no"))));
  for(var row:jdbc.queryForList("select e.*,u.display_name actor_name from lot_location_events e left join users u on u.id=e.actor_id where e.lot_id=? and e.location_type in ('CANCELLED','COMPLETED')",lot))events.add(event("lifecycle",row,"CANCELLED".equals(row.get("location_type"))?"CANCELLED":"RECORDED_COMPLETION",time(row.get("occurred_at")),null,null,null,null,null,null,null,detail(row.get("detail"))));
  if(events.stream().noneMatch(e->e.type().equals("PRODUCTION_RELEASED")))events.add(new Event("legacy:"+lot,"LOT_CREATED",time(summary.get("created_at")),actor(summary.get("created_by")),null,null,null,null,null,null,null,"Production release was not separately recorded",Map.of()));
  events.sort(Comparator.comparing(Event::occurredAt).thenComparingInt(e->priority(e.type())).thenComparing(Event::id));
  // Only attach an otherwise unlinked event when a unique recorded visit time window proves it.
  var linked=new ArrayList<Event>();for(var e:events){UUID visit=e.visitId();if(visit==null&&e.station()!=null){for(int i=0;i<visits.size();i++){var v=visits.get(i);var start=time(v.get("dispatched_at"));var end=i+1<visits.size()?time(visits.get(i+1).get("dispatched_at")):null;if(e.station().equals(v.get("station_name"))&&start!=null&&!e.occurredAt().isBefore(start)&&(end==null||e.occurredAt().isBefore(end)))visit=uuid(v.get("id"));}}linked.add(new Event(e.id(),e.type(),e.occurredAt(),e.actor(),visit,e.executionId(),e.station(),e.process(),e.resource(),e.fromLocation(),e.toLocation(),e.reason(),e.detail()));}
  for(var visit:visits){UUID id=uuid(visit.get("id"));visit.put("events",linked.stream().filter(e->id.equals(e.visitId())).toList());}
  String physical=physical(summary);summary.put("confirmed_location",physical);summary.put("location_note","CANCELLED".equals(summary.get("status"))?"Cancellation retains the last recorded location and any occupied resources until manual removal is confirmed":null);
  summary.put("destination",Set.of("DISPATCHED").contains(string(summary.get("status")))?visits.stream().filter(v->"DISPATCHED".equals(v.get("status"))).map(v->string(v.get("station_name"))).findFirst().orElse(null):null);
  var groups=summary.get("group_id")==null?List.<Map<String,Object>>of():jdbc.queryForList("select l.id,l.lot_number,l.quantity,l.quantity_unit,l.status,l.created_at,l.completed_at,extract(epoch from(coalesce(l.completed_at,l.cancelled_at,transaction_timestamp())-l.created_at))::bigint recorded_elapsed_seconds,"+LotProgressSql.columns(true)+" from lots l "+LotProgressSql.JOIN+" where l.group_id=? and "+access.lotPredicate("l.id")+" order by l.lot_sequence,l.id",summary.get("group_id"));
  boolean qualityAvailable="PC".equals(access.clientType())?Set.of("NW","ADMIN_IT").contains(access.role()):!access.styleConfigurator();
  var quality=qualityAvailable?jdbc.queryForList("select q.*,u.display_name operator_name from qc_inspections q left join users u on u.id=q.operator_id where q.lot_id=?",lot):List.<Map<String,Object>>of();
  Timing timing=timing(linked,now,time(summary.get("completed_at")),time(summary.get("cancelled_at")));
  return new Journey(summary,route,removed(lot),visits,List.copyOf(linked),timing,groups,quality,qualityAvailable);
 }
 private String actor(Object id){if(id==null)return "Not recorded";var rows=jdbc.queryForList("select display_name from users where id=?",String.class,id);return rows.isEmpty()?"Not recorded":rows.getFirst();}
 private String physical(Map<String,Object> lot){
  String type=string(lot.get("current_location_type"));Object id=lot.get("current_location_id");
  if(type==null||id==null)return "Not recorded";
  String sql=switch(type){case "TROLLEY"->"select code from trolleys where id=?";case "STORAGE"->"select code from storage_locations where id=?";case "PROCESS_AREA"->"select name from stations where id=?";default->null;};
  if(sql==null)return "Not recorded";var rows=jdbc.queryForList(sql,String.class,id);return rows.isEmpty()?"Not recorded":type.replace('_',' ')+" · "+rows.getFirst();
 }
 private List<Map<String,Object>> removed(UUID lot){
  var result=new ArrayList<Map<String,Object>>();
  for(var revision:jdbc.queryForList("select revision_no,before_snapshot::text,after_snapshot::text from lot_route_revisions where lot_id=? order by revision_no",lot)){
   try {
    List<Map<String,Object>> before=json.readValue(string(revision.get("before_snapshot")),new TypeReference<>(){}),after=json.readValue(string(revision.get("after_snapshot")),new TypeReference<>(){});
    var counts=new HashMap<String,Integer>();for(var step:after)counts.merge(step.get("station_id")+":"+step.get("process_id"),1,Integer::sum);
    for(var step:before){String key=step.get("station_id")+":"+step.get("process_id");int left=counts.getOrDefault(key,0);if(left>0){counts.put(key,left-1);continue;}
     if(step.get("process_id")==null)continue;var row=new LinkedHashMap<>(step);row.put("removed",true);row.put("removed_in_revision",revision.get("revision_no"));
     var names=jdbc.queryForList("select p.name process_name,s.name station_name from processes p join stations s on s.id=p.station_id where p.id=?",uuid(step.get("process_id")));if(!names.isEmpty())for(var name:names.getFirst().entrySet())row.putIfAbsent(name.getKey(),name.getValue());result.add(row);}
   }catch(com.fasterxml.jackson.core.JsonProcessingException ex){throw new IllegalStateException("Unreadable route history",ex);}
  }return result;
 }
 private static int priority(String type){return switch(type){case "PRODUCTION_RELEASED","LOT_CREATED"->0;case "TROLLEY_LINKED"->10;case "DISPATCHED","REQUESTED"->20;case "ACCEPTED"->25;case "RECEIVED_COMBINED","RECEIVED_AND_PLACED","ARRIVED"->30;case "STORAGE_IN","STORAGE_OUT","PROCESS_CHOSEN"->40;case "PROCESS_STARTED","PROCESS_RESUMED"->50;case "PROCESS_PAUSED","PROCESS_BLOCKED"->60;case "PROCESS_FINISHED","PROCESS_SKIPPED"->70;case "CANCELLED","RECORDED_COMPLETION","FINAL_UNLOADING"->90;default->80;};}
 public static Timing timing(List<Event> events,OffsetDateTime asOf,OffsetDateTime completed,OffsetDateTime cancelled){
  var categories=new LinkedHashMap<String,Long>();for(String key:List.of("PREPARATION","APPROVAL_WAITING","TRANSPORT_RELATED","TRANSIT","ARRIVAL_WAITING","STORAGE","STORAGE_TO_PROCESS","LOADING","PROCESSING","PAUSED","UNLOADING","WAITING","SUSPENDED","UNMEASURED"))categories.put(key,0L);
  var intervals=new ArrayList<Interval>();OffsetDateTime start=events.stream().filter(e->e.type().equals("PRODUCTION_RELEASED")||e.type().equals("LOT_CREATED")).map(Event::occurredAt).min(OffsetDateTime::compareTo).orElse(null);
  boolean knownStart=events.stream().anyMatch(e->e.type().equals("PRODUCTION_RELEASED"));OffsetDateTime finalUnload=events.stream().filter(e->e.type().equals("FINAL_UNLOADING")).map(Event::occurredAt).max(OffsetDateTime::compareTo).orElse(null);
  OffsetDateTime stop=finalUnload!=null?finalUnload:completed!=null?completed:cancelled!=null?cancelled:asOf;boolean running=finalUnload==null&&completed==null&&cancelled==null;
  if(start==null)return new Timing(asOf,null,0,0,0,categories,List.of(),false,List.of("Production release"));
  OffsetDateTime cursor=start;String state=knownStart?"PREPARATION":"UNMEASURED",previous=null;
  for(var event:events){if(event.occurredAt().isBefore(start)||event.occurredAt().isAfter(stop))continue;
   String next=switch(event.type()){
    case "CANCELLED"->"SUSPENDED";
    case "PRODUCTION_RESUMED"->"IN_STORAGE".equals(event.detail().get("restoredStatus"))?"STORAGE":"DISPATCHED".equals(event.detail().get("restoredStatus"))?"TRANSIT":"WAITING";
    case "PRODUCTION_RELEASED"->"PREPARATION";case "REQUESTED"->"APPROVAL_WAITING";case "ACCEPTED"->"TRANSIT".equals(state)?"TRANSIT":"TRANSPORT_RELATED";case "ARRIVED"->"ARRIVAL_WAITING";
    case "TROLLEY_LINKED"->"TRANSIT".equals(state)?"TRANSIT":"WAITING";case "DISPATCHED"->"TRANSIT";case "RECEIVED_COMBINED"->"UNMEASURED";
    case "RECEIVED_AND_PLACED"->"STORAGE".equals(event.detail().get("destinationType"))?"STORAGE":"LOADING";
    case "STORAGE_IN"->"STORAGE";case "STORAGE_OUT"->"STORAGE_TO_PROCESS";case "PROCESS_CHOSEN"->"LOADING";
    case "PROCESS_STARTED","PROCESS_RESUMED"->"PROCESSING";case "PROCESS_PAUSED","PROCESS_BLOCKED"->"PAUSED";case "PROCESS_FINISHED","PROCESS_SKIPPED"->"UNLOADING";default->state;
   };
   if("SUSPENDED".equals(state)&&!"PRODUCTION_RESUMED".equals(event.type()))next="SUSPENDED";
   if(!next.equals(state)){long seconds=Math.max(0,Duration.between(cursor,event.occurredAt()).getSeconds());if(seconds>0){intervals.add(new Interval(state,cursor,event.occurredAt(),seconds,false,previous,event.id()));categories.merge(state,seconds,Long::sum);}cursor=event.occurredAt();state=next;previous=event.id();}
  }
  long tail=Math.max(0,Duration.between(cursor,stop).getSeconds());if(tail>0){intervals.add(new Interval(state,cursor,stop,tail,running,previous,null));categories.merge(state,tail,Long::sum);}
  long elapsed=categories.values().stream().mapToLong(Long::longValue).sum(),unknown=categories.get("UNMEASURED");var missing=new ArrayList<String>();
  if(!knownStart)missing.add("Production release");if(events.stream().noneMatch(e->e.type().equals("ACCEPTED")))missing.add("Separate acceptance");if(events.stream().noneMatch(e->e.type().equals("ARRIVED")))missing.add("Separate arrival scan");if(finalUnload==null)missing.add("Final unloading confirmation");
  return new Timing(asOf,knownStart&&finalUnload!=null?Math.max(0,Duration.between(start,finalUnload).getSeconds()):null,elapsed,elapsed-unknown,unknown,categories,List.copyOf(intervals),finalUnload!=null,List.copyOf(missing));
 }
}
