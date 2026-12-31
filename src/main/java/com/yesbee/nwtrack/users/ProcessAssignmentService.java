package com.yesbee.nwtrack.users;

import jakarta.validation.constraints.NotNull;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

@Service
public class ProcessAssignmentService {
    private final JdbcTemplate jdbc;
    public ProcessAssignmentService(JdbcTemplate jdbc){this.jdbc=jdbc;}
    public List<View> forUsername(String username){return list(jdbc.queryForObject("select id from users where lower(username)=lower(?)",UUID.class,username));}
    public List<View> list(UUID user){
        return jdbc.query("select a.process_id,p.name,p.station_id,s.code,true,p.active,s.active from effective_user_process_assignments a join processes p on p.id=a.process_id join stations s on s.id=p.station_id where a.user_id=? order by s.code,p.name,p.id",
            (rs,n)->new View(rs.getObject(1,UUID.class),rs.getString(2),rs.getObject(3,UUID.class),rs.getString(4),rs.getBoolean(5),rs.getBoolean(6),rs.getBoolean(7)),user);
    }
    public List<StationView> stations(UUID user){
        return jdbc.query("select g.station_id,s.code,s.name,s.active,s.is_station_zero,g.all_processes from user_station_grants g join stations s on s.id=g.station_id where g.user_id=? order by s.code,s.id",
            (rs,n)->new StationView(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getBoolean(4),rs.getBoolean(5),rs.getBoolean(6),
                jdbc.queryForList("select process_id from user_process_assignments a join processes p on p.id=a.process_id where a.user_id=? and p.station_id=? order by process_id",UUID.class,user,rs.getObject(1,UUID.class))),user);
    }
    @Transactional public void replace(UUID user,List<Command> legacy){replace(user,legacy,null);}
    @Transactional public void replace(UUID user,List<Command> legacy,List<StationCommand> stations){
        jdbc.queryForObject("select id from users where id=? for update",UUID.class,user);
        String role=jdbc.queryForObject("select r.code from roles r join user_roles ur on ur.role_id=r.id where ur.user_id=?",String.class,user);
        String workflow=jdbc.queryForObject("select r.pad_workflow from roles r join user_roles ur on ur.role_id=r.id where ur.user_id=?",String.class,user);
        if("STYLE_CONFIGURATOR".equals(role)||"PREPARATION_DISPATCH".equals(workflow)) {
            if((legacy!=null&&!legacy.isEmpty())||(stations!=null&&!stations.isEmpty()))
                throw new IllegalArgumentException("Preparation and Dispatch Station 0 access is automatic; station assignments are not supported");
            jdbc.update("delete from user_process_assignments where user_id=?",user);
            jdbc.update("delete from user_station_grants where user_id=?",user);
            return;
        }
        List<StationCommand> commands=stations;
        if(commands==null){
            Map<UUID,List<UUID>> grouped=new LinkedHashMap<>();
            Set<UUID> ids=new HashSet<>();
            for(Command item:legacy==null?List.<Command>of():legacy){
                if(item==null||item.processId()==null||!ids.add(item.processId()))throw new IllegalArgumentException("Process assignments must contain unique non-null process IDs");
                UUID station=jdbc.queryForObject("select station_id from processes where id=?",UUID.class,item.processId());
                grouped.computeIfAbsent(station,k->new ArrayList<>()).add(item.processId());
            }
            commands=grouped.entrySet().stream().map(e->new StationCommand(e.getKey(),false,e.getValue())).toList();
        }
        Set<UUID> seen=new HashSet<>();
        for(StationCommand item:commands){
            if(item==null||item.stationId()==null||!seen.add(item.stationId()))throw new IllegalArgumentException("Station assignments must contain unique non-null station IDs");
            var station=jdbc.queryForMap("select active,is_station_zero from stations where id=?",item.stationId());
            // Existing inactive assignments may be retained; new inactive grants are refused.
            if(!Boolean.TRUE.equals(station.get("active")) && jdbc.queryForObject("select count(*) from user_station_grants where user_id=? and station_id=?",Integer.class,user,item.stationId())==0)
                throw new IllegalArgumentException("Cannot assign an inactive station");
            boolean zero=Boolean.TRUE.equals(station.get("is_station_zero"));
            if(zero&&role.startsWith("CUSTOM_")&&"PROCESS_EXECUTION".equals(workflow))throw new IllegalArgumentException("Process Execution uses assigned processes, not Station 0");
            if(!Set.of("PROCESS_MANAGER","SUPERVISOR").contains(role) && !role.startsWith("CUSTOM_"))
                throw new IllegalArgumentException("This role cannot be assigned to this station");
            List<UUID> processes=item.processIds()==null?List.of():item.processIds();
            if(item.allProcesses()&&!processes.isEmpty())throw new IllegalArgumentException("All processes cannot include a specific process list");
            if(!item.allProcesses()&&processes.isEmpty()&&!zero)throw new IllegalArgumentException("Select at least one process or All processes");
            if(new HashSet<>(processes).size()!=processes.size()||processes.stream().anyMatch(Objects::isNull))throw new IllegalArgumentException("Process IDs must be unique and non-null");
            for(UUID process:processes){
                if(jdbc.queryForObject("select count(*) from processes where id=? and station_id=?",Integer.class,process,item.stationId())!=1)
                    throw new IllegalArgumentException("Selected process does not belong to the station");
                if(jdbc.queryForObject("select count(*) from processes where id=? and active",Integer.class,process)==0 && jdbc.queryForObject("select count(*) from effective_user_process_assignments where user_id=? and process_id=?",Integer.class,user,process)==0)
                    throw new IllegalArgumentException("Cannot assign an inactive process");
            }
        }
        jdbc.update("delete from user_process_assignments where user_id=?",user);
        jdbc.update("delete from user_station_grants where user_id=?",user);
        for(StationCommand item:commands){
            jdbc.update("insert into user_station_grants(user_id,station_id,all_processes) values (?,?,?)",user,item.stationId(),item.allProcesses());
            for(UUID process:item.processIds()==null?List.<UUID>of():item.processIds())
                jdbc.update("insert into user_process_assignments(user_id,process_id,active_on_shift) values (?,?,true)",user,process);
        }
    }
    public record Command(@NotNull UUID processId,Boolean activeOnShift){}
    public record StationCommand(@NotNull UUID stationId,boolean allProcesses,List<UUID> processIds){}
    public record StationView(UUID stationId,String stationNumber,String stationName,boolean stationActive,boolean stationZero,boolean allProcesses,List<UUID> processIds){}
    public record View(UUID processId,String processName,UUID stationId,String stationNumber,boolean activeOnShift,boolean processActive,boolean stationActive){}
}
