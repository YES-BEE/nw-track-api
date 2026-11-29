package com.yesbee.nwtrack.workflow;

import com.yesbee.nwtrack.qc.QcService;
import com.yesbee.nwtrack.shared.BusinessRuleException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class ProcessMachineService {
    private final JdbcTemplate jdbc;
    private final OperationsService operations;
    private final StationAccessService access;
    private final QcService qc;
    private final TrolleyAssignmentService assignments;

    public ProcessMachineService(JdbcTemplate jdbc, OperationsService operations, StationAccessService access,
            QcService qc, TrolleyAssignmentService assignments) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.access = access;
        this.qc = qc;
        this.assignments = assignments;
    }

    @Transactional
    public String transition(UUID executionId, String action, String reason, String processNfcUid,
            List<String> machineNfcUids, UUID actor) {
        String target = switch (action) {
            case "start", "resume" -> "IN_PROGRESS";
            case "pause" -> "PAUSED";
            case "block" -> "BLOCKED";
            case "unblock" -> "PENDING";
            case "skip" -> "SKIPPED";
            case "complete" -> "COMPLETED";
            default -> throw new IllegalArgumentException(action);
        };
        access.assertCanExecute(actor, executionId);
        Execution execution = lockExecutionLot(executionId);
        if ("start".equals(action)) {
            if ("STORAGE".equals(execution.locationType()) || "IN_STORAGE".equals(execution.lotStatus())) {
                throw new BusinessRuleException("STORAGE_RETRIEVAL_REQUIRED",
                        "Retrieve the Lot from storage before starting work");
            }
            startMachines(executionId, processNfcUid, machineNfcUids, actor, execution);
        }

        String status = operations.transition(executionId, target, reason, actor, false);
        if ("start".equals(action)) {
            placeInProcessArea(execution, actor);
        }
        return status;
    }

    private void placeInProcessArea(Execution execution, UUID actor) {
        assignments.releaseActive(execution.lotId(), actor);
        if (!"PROCESS_AREA".equals(execution.locationType())
                || !Objects.equals(execution.stationId(), execution.locationId())) {
            jdbc.update("""
                    update lots set current_location_type='PROCESS_AREA',current_location_id=?,version=version+1
                    where id=?
                    """, execution.stationId(), execution.lotId());
            jdbc.update("""
                    insert into lot_location_events(lot_id,location_type,location_id,actor_id)
                    values (?,'PROCESS_AREA',?,?)
                    """, execution.lotId(), execution.stationId(), actor);
        }
    }

    @Transactional
    public void replaceMachine(UUID executionId, String oldUid, String newUid, String reason, UUID actor) {
        access.assertCanExecute(actor, executionId);
        Execution execution = lockExecutionLot(executionId);
        UUID oldMachine = machine(oldUid);
        UUID replacement = machine(newUid);
        verifyMachineProcess(replacement, execution.processId());
        Map<String, Object> usage = one("""
                select pmu.id,m.station_id from process_machine_usage pmu join machines m on m.id=pmu.machine_id
                where pmu.process_execution_id=? and pmu.machine_id=? and pmu.completed_at is null for update
                """, executionId, oldMachine);
        verifyMachineAvailable(replacement, (UUID) usage.get("station_id"));
        jdbc.update("update process_machine_usage set completed_at=now(),completed_by=?,reason=? where id=?",
                actor, reason, usage.get("id"));
        jdbc.update("""
                update machines set status=case when not active then 'INACTIVE'
                    when status in ('DOWN','MAINTENANCE') then status else 'AVAILABLE' end,
                    version=version+1 where id=?
                """, oldMachine);
        jdbc.update("""
                insert into process_machine_usage(id,process_execution_id,machine_id,started_by,replacement_for_usage_id,reason)
                values (?,?,?,?,?,?)
                """, UUID.randomUUID(), executionId, replacement, actor, usage.get("id"), reason);
        jdbc.update("update machines set status='IN_USE',version=version+1 where id=?", replacement);
        // V14 queues LOT_UPDATED when the lot version changes, including while a process is paused.
        jdbc.update("update lots set version=version+1 where id=?", execution.lotId());
        jdbc.update("""
                insert into audit_log(actor_id,action,object_type,object_id,outcome,reason,detail)
                values (?,'REPLACE_MACHINE','PROCESS_EXECUTION',?,'SUCCESS',?,
                        jsonb_build_object('oldMachineId',?::text,'newMachineId',?::text))
                """, actor, executionId, reason, oldMachine.toString(), replacement.toString());
    }

    private void startMachines(UUID executionId, String processUid, List<String> machineUids,
            UUID actor, Execution execution) {
        String mode = jdbc.queryForObject("select nfc_mode from processes where id=? and active",
                String.class, execution.processId());
        if ("PROCESS".equals(mode)) {
            if (machineUids != null && !machineUids.isEmpty()) {
                throw new BusinessRuleException("NFC_MODE_MISMATCH", "Process mode does not accept device scans");
            }
            verifyProcessTag(processUid, execution.processId());
            return;
        }
        if (processUid != null && !processUid.isBlank()) {
            throw new BusinessRuleException("NFC_MODE_MISMATCH", "Device mode does not accept a process scan");
        }
        if (machineUids == null || machineUids.size() != 1) {
            throw new BusinessRuleException("MACHINE_SCAN_REQUIRED", "Scan exactly one Device before starting the Process");
        }
        UUID machineId = machine(machineUids.getFirst());
        verifyMachineProcess(machineId, execution.processId());
        verifyMachineAvailable(machineId, execution.stationId());
        jdbc.update("insert into process_machine_usage(id,process_execution_id,machine_id,started_by) values (?,?,?,?)",
                UUID.randomUUID(), executionId, machineId, actor);
        jdbc.update("update machines set status='IN_USE',version=version+1 where id=?", machineId);
    }

    @Transactional
    public String completeQuality(UUID executionId, int passed, int rejected, String remarks, UUID actor) {
        access.assertCanExecute(actor, executionId);
        lockExecutionLot(executionId);
        qc.completeExecution(executionId, passed, rejected, remarks, actor);
        return "COMPLETED";
    }

    private void verifyMachineProcess(UUID machineId, UUID processId) {
        if (jdbc.queryForObject("select count(*) from machines where id=? and process_id=?",
                Integer.class, machineId, processId) != 1) {
            throw new BusinessRuleException("DEVICE_PROCESS_MISMATCH", "Device does not belong to this process");
        }
    }

    private void verifyProcessTag(String uid, UUID processId) {
        if (uid == null || uid.isBlank()) {
            throw new BusinessRuleException("PROCESS_SCAN_REQUIRED", "Scan the Process NFC tag");
        }
        Integer count = jdbc.queryForObject("""
                select count(*) from nfc_tags where uid=? and process_id=? and asset_type='PROCESS' and active
                """, Integer.class, uid.trim().toUpperCase(Locale.ROOT), processId);
        if (count == null || count == 0) {
            throw new BusinessRuleException("PROCESS_NFC_MISMATCH", "Scanned Process NFC does not match the execution");
        }
    }

    private UUID machine(String uid) {
        if (uid == null || uid.isBlank()) {
            throw new BusinessRuleException("MACHINE_NFC_INVALID", "Machine NFC is unknown or inactive");
        }
        List<UUID> ids = jdbc.query("select machine_id from nfc_tags where uid=? and asset_type='MACHINE' and active",
                (rs, rowNum) -> (UUID) rs.getObject(1), uid.trim().toUpperCase(Locale.ROOT));
        if (ids.isEmpty()) {
            throw new BusinessRuleException("MACHINE_NFC_INVALID", "Machine NFC is unknown or inactive");
        }
        return ids.getFirst();
    }

    private void verifyMachineAvailable(UUID machineId, UUID stationId) {
        var available = jdbc.queryForList("""
                select id from machines where id=? and station_id=? and active and status='AVAILABLE' for update
                """, machineId, stationId);
        if (available.isEmpty()) {
            throw new BusinessRuleException("MACHINE_UNAVAILABLE",
                    "Machine is unavailable, already in use, or belongs to another Station");
        }
    }

    private Execution lockExecutionLot(UUID executionId) {
        var row = one("""
                select pe.process_id,sv.station_id,l.id lot_id,l.status,l.current_location_type,l.current_location_id
                from process_executions pe join station_visits sv on sv.id=pe.station_visit_id
                join lots l on l.id=sv.lot_id where pe.id=? for update of l
                """, executionId);
        return new Execution((UUID) row.get("process_id"), (UUID) row.get("station_id"),
                (UUID) row.get("lot_id"), (String) row.get("status"),
                (String) row.get("current_location_type"), (UUID) row.get("current_location_id"));
    }

    private Map<String, Object> one(String sql, Object... args) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, args);
        if (rows.isEmpty()) {
            throw new BusinessRuleException("NOT_FOUND", "Requested execution or Machine usage was not found");
        }
        return rows.getFirst();
    }

    private record Execution(UUID processId, UUID stationId, UUID lotId,
                             String lotStatus, String locationType, UUID locationId) {}
}
