package com.yesbee.nwtrack.workflow;

import com.yesbee.nwtrack.shared.BusinessRuleException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import com.yesbee.nwtrack.qc.QcService;
import java.util.Locale;

@Service
public class ProcessMachineService {
    private final JdbcTemplate jdbc;private final OperationsService operations;private final StationAccessService access;private final QcService qc;private final TrolleyAssignmentService assignments;
    public ProcessMachineService(JdbcTemplate jdbc,OperationsService operations,StationAccessService access,QcService qc,TrolleyAssignmentService assignments){this.jdbc=jdbc;this.operations=operations;this.access=access;this.qc=qc;this.assignments=assignments;}

    @Transactional
    public String transition(UUID executionId,String action,String reason,String processNfcUid,List<String> machineNfcUids,UUID actor){
        String target=switch(action){case"start","resume"->"IN_PROGRESS";case"pause"->"PAUSED";case"block"->"BLOCKED";case"unblock"->"PENDING";case"skip"->"SKIPPED";case"complete"->"COMPLETED";default->throw new IllegalArgumentException(action);};
        access.assertCanExecute(actor,executionId);
        Map<String,Object> lot=lockLot(executionId);
        if(Set.of("CANCELLED","COMPLETED").contains(lot.get("status")))throw new BusinessRuleException("LOT_NOT_ACTIVE","The lot is not active");
        if("start".equals(action)){
            if("STORAGE".equals(lot.get("current_location_type"))||"IN_STORAGE".equals(lot.get("status")))
                throw new BusinessRuleException("STORAGE_RETRIEVAL_REQUIRED","Retrieve the Lot from storage before starting the Process");
            startMachines(executionId,processNfcUid,machineNfcUids,actor);
        }

        String status=operations.transition(executionId,target,reason,actor,false);
        if("start".equals(action)){
            UUID lotId=(UUID)lot.get("id"),stationId=(UUID)lot.get("station_id");
            assignments.releaseActive(lotId,actor);
            jdbc.update("update lots set current_location_type='PROCESS_AREA',current_location_id=?,version=version+1 where id=?",stationId,lotId);
            if(!"PROCESS_AREA".equals(lot.get("current_location_type"))||!stationId.equals(lot.get("current_location_id")))
                jdbc.update("insert into lot_location_events(lot_id,location_type,location_id,actor_id,detail) values (?,'PROCESS_AREA',?,?,jsonb_build_object('action','PROCESS_STARTED','executionId',?::text))",lotId,stationId,actor,executionId.toString());
        }
        if(Set.of("complete","skip").contains(action))releaseMachines(executionId,actor);
        return status;
    }

    @Transactional
    public void replaceMachine(UUID executionId,String oldUid,String newUid,String reason,UUID actor){
        access.assertCanExecute(actor,executionId);
        Map<String,Object> lot=lockLot(executionId);
        if(Set.of("CANCELLED","COMPLETED").contains(lot.get("status")))throw new BusinessRuleException("LOT_NOT_ACTIVE","The lot is not active");
        UUID oldMachine=machine(oldUid),replacement=machine(newUid);
        verifyMachineProcess(replacement,execution(executionId).processId());
        Map<String,Object> usage=one("select pmu.id,m.station_id from process_machine_usage pmu join machines m on m.id=pmu.machine_id where pmu.process_execution_id=? and pmu.machine_id=? and pmu.completed_at is null for update",executionId,oldMachine);
        UUID station=(UUID)usage.get("station_id");verifyMachineAvailable(replacement,station);
        jdbc.update("update process_machine_usage set completed_at=now(),completed_by=?,reason=? where id=?",actor,reason,usage.get("id"));
        jdbc.update("update machines set status=case when status in ('DOWN','MAINTENANCE') then status else 'AVAILABLE' end,version=version+1 where id=?",oldMachine);
        jdbc.update("insert into process_machine_usage(id,process_execution_id,machine_id,started_by,replacement_for_usage_id,reason) values (?,?,?,?,?,?)",UUID.randomUUID(),executionId,replacement,actor,usage.get("id"),reason);
        jdbc.update("update machines set status='IN_USE',version=version+1 where id=?",replacement);
        jdbc.update("update lots set version=version+1 where id=?",lot.get("id"));
        jdbc.update("insert into audit_log(actor_id,action,object_type,object_id,outcome,reason,detail) values (?,'REPLACE_MACHINE','PROCESS_EXECUTION',?,'SUCCESS',?,jsonb_build_object('oldMachineId',?,'newMachineId',?))",actor,executionId,reason,oldMachine,replacement);
    }

    private void startMachines(UUID executionId,String processUid,List<String> machineUids,UUID actor){
        Execution e=execution(executionId);String mode=jdbc.queryForObject("select nfc_mode from processes where id=? and active",String.class,e.processId());if("PROCESS".equals(mode)){if(machineUids!=null&&!machineUids.isEmpty())throw new BusinessRuleException("NFC_MODE_MISMATCH","Process mode does not accept device scans");verifyProcessTag(processUid,e.processId());return;}if(processUid!=null&&!processUid.isBlank())throw new BusinessRuleException("NFC_MODE_MISMATCH","Device mode does not accept a process scan");
        if(machineUids==null||machineUids.size()!=1)throw new BusinessRuleException("MACHINE_SCAN_REQUIRED","Scan exactly one Device before starting the Process");
        Set<UUID> machines=new LinkedHashSet<>();for(String uid:machineUids)machines.add(machine(uid));
        if(machines.size()!=machineUids.size())throw new BusinessRuleException("DUPLICATE_MACHINE_SCAN","The same Machine was scanned more than once");
        for(UUID machine:machines){verifyMachineProcess(machine,e.processId());verifyMachineAvailable(machine,e.stationId());jdbc.update("insert into process_machine_usage(id,process_execution_id,machine_id,started_by) values (?,?,?,?)",UUID.randomUUID(),executionId,machine,actor);jdbc.update("update machines set status='IN_USE',version=version+1 where id=?",machine);}
    }
    @Transactional public String completeQuality(UUID executionId,int passed,int rejected,String remarks,UUID actor){return completeQualityDecimal(executionId,java.math.BigDecimal.valueOf(passed),java.math.BigDecimal.valueOf(rejected),remarks,actor);}
    @Transactional public String completeQualityDecimal(UUID executionId,java.math.BigDecimal passed,java.math.BigDecimal rejected,String remarks,UUID actor){access.assertCanExecute(actor,executionId);qc.completeExecutionDecimal(executionId,passed,rejected,remarks,actor);releaseMachines(executionId,actor);return "COMPLETED";}
    private void verifyMachineProcess(UUID machine,UUID process){if(jdbc.queryForObject("select count(*) from machines where id=? and process_id=?",Integer.class,machine,process)!=1)throw new BusinessRuleException("DEVICE_PROCESS_MISMATCH","Device does not belong to this process");}
    private void releaseMachines(UUID executionId,UUID actor){List<UUID> ids=jdbc.query("select machine_id from process_machine_usage where process_execution_id=? and completed_at is null",(rs,n)->(UUID)rs.getObject(1),executionId);jdbc.update("update process_machine_usage set completed_at=now(),completed_by=? where process_execution_id=? and completed_at is null",actor,executionId);for(UUID id:ids)jdbc.update("update machines set status='AVAILABLE',version=version+1 where id=? and status='IN_USE'",id);}
    private void verifyProcessTag(String uid,UUID process){if(uid==null||uid.isBlank())throw new BusinessRuleException("PROCESS_SCAN_REQUIRED","Scan the Process NFC tag");Integer count=jdbc.queryForObject("select count(*) from nfc_tags where uid=? and process_id=? and asset_type='PROCESS' and active",Integer.class,uid.trim().toUpperCase(Locale.ROOT),process);if(count==null||count==0)throw new BusinessRuleException("PROCESS_NFC_MISMATCH","Scanned Process NFC does not match the execution");}
    private UUID machine(String uid){List<UUID> ids=jdbc.query("select machine_id from nfc_tags where uid=? and asset_type='MACHINE' and active",(rs,n)->(UUID)rs.getObject(1),uid.trim().toUpperCase(Locale.ROOT));if(ids.isEmpty())throw new BusinessRuleException("MACHINE_NFC_INVALID","Machine NFC is unknown or inactive");return ids.getFirst();}
    private void verifyMachineAvailable(UUID id,UUID station){Integer count=jdbc.queryForObject("select count(*) from machines where id=? and station_id=? and active and status='AVAILABLE'",Integer.class,id,station);if(count==null||count==0)throw new BusinessRuleException("MACHINE_UNAVAILABLE","Machine is unavailable, already in use, or belongs to another Station");}
    private Execution execution(UUID id){Map<String,Object> row=one("select pe.process_id,sv.station_id from process_executions pe join station_visits sv on sv.id=pe.station_visit_id where pe.id=?",id);return new Execution((UUID)row.get("process_id"),(UUID)row.get("station_id"));}
    private Map<String,Object> lockLot(UUID executionId){
        return one("select l.id,l.status,l.current_location_type,l.current_location_id,sv.station_id from lots l join station_visits sv on sv.lot_id=l.id join process_executions pe on pe.station_visit_id=sv.id where pe.id=? for update of l",executionId);
    }
    private Map<String,Object> one(String sql,Object...args){List<Map<String,Object>> rows=jdbc.queryForList(sql,args);if(rows.isEmpty())throw new BusinessRuleException("NOT_FOUND","Requested execution or Machine usage was not found");return rows.getFirst();}
    private record Execution(UUID processId,UUID stationId){}
}
