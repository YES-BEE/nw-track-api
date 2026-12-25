package com.yesbee.nwtrack.production;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;

/** An ordered recipe occurrence, including an optional duration snapshot in seconds. */
public record StyleProcessStep(@NotNull UUID processId,@Positive Integer targetDurationSeconds) {
    public static List<UUID> ids(List<UUID> legacy,List<StyleProcessStep> steps){
        if(legacy!=null&&steps!=null)throw new IllegalArgumentException("Supply processes or legacy processIds, not both");
        if(steps==null)return legacy;
        if(steps.isEmpty()||steps.stream().anyMatch(s->s==null||s.processId()==null||s.targetDurationSeconds()!=null&&s.targetDurationSeconds()<=0))throw new IllegalArgumentException("Processes require an ID and a positive whole-second duration when supplied");
        return steps.stream().map(StyleProcessStep::processId).toList();
    }
    public static void apply(JdbcTemplate jdbc,UUID style,List<StyleProcessStep> steps){
        if(steps==null)return;
        int sequence=0;
        for(var step:steps)if(jdbc.update("update style_processes set target_duration_seconds=? where style_id=? and sequence_no=? and process_id=?",step.targetDurationSeconds(),style,++sequence,step.processId())!=1)throw new IllegalArgumentException("Recipe occurrence does not match the selected process");
    }
    public static void replace(JdbcTemplate jdbc,UUID style,List<UUID> processes){
        Map<UUID,List<Integer>> prior=new HashMap<>();
        jdbc.query("select process_id,target_duration_seconds from style_processes where style_id=? order by sequence_no",rs->{prior.computeIfAbsent((UUID)rs.getObject(1),id->new ArrayList<>()).add(rs.getObject(2,Integer.class));},style);
        jdbc.update("delete from style_processes where style_id=?",style);
        Map<UUID,Integer> occurrences=new HashMap<>();int sequence=0;
        for(UUID process:processes){int occurrence=occurrences.merge(process,1,Integer::sum)-1;var saved=prior.get(process);Integer target=saved!=null&&occurrence<saved.size()?saved.get(occurrence):jdbc.queryForObject("select target_duration_seconds from processes where id=?",Integer.class,process);jdbc.update("insert into style_processes(id,style_id,process_id,sequence_no,target_duration_seconds) values (?,?,?,?,?)",UUID.randomUUID(),style,process,++sequence,target);}
    }
    /** Update only work that has never started, when the complete occurrence order still matches. */
    public static boolean retargetPending(JdbcTemplate jdbc,UUID lot,UUID style){
        var planned=jdbc.queryForList("select sp.process_id,p.station_id,sp.sequence_no,sp.target_duration_seconds from style_processes sp join processes p on p.id=sp.process_id where sp.style_id=? order by sp.sequence_no",style);
        var actual=jdbc.queryForList("select pe.id,pe.process_id,sv.station_id,pe.started_at,pe.status from process_executions pe join station_visits sv on sv.id=pe.station_visit_id join lot_route_entries lr on lr.id=sv.lot_route_entry_id where sv.lot_id=? and not(pe.status='SKIPPED' and coalesce(pe.reason,'') like 'Superseded by Manager route revision:%') order by lr.sequence_no,pe.sequence_no",lot);
        if(planned.size()!=actual.size())return false;
        for(int i=0;i<planned.size();i++)if(!Objects.equals(planned.get(i).get("process_id"),actual.get(i).get("process_id"))||!Objects.equals(planned.get(i).get("station_id"),actual.get(i).get("station_id")))return false;
        for(int i=0;i<planned.size();i++){var step=actual.get(i);var target=planned.get(i);if(step.get("started_at")==null&&!Set.of("COMPLETED","SKIPPED").contains(step.get("status")))jdbc.update("update process_executions set planned_duration_seconds=?,style_process_sequence=?,version=version+1 where id=?",target.get("target_duration_seconds"),target.get("sequence_no"),step.get("id"));}
        return true;
    }
}
