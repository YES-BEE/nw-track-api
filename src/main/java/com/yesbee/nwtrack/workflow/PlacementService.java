package com.yesbee.nwtrack.workflow;

import com.yesbee.nwtrack.shared.BusinessRuleException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import jakarta.validation.constraints.NotNull;
import com.yesbee.nwtrack.storage.StorageUnitService;
import com.fasterxml.jackson.annotation.JsonAlias;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

@Service
public class PlacementService {
    private final JdbcTemplate jdbc;
    private final StationAccessService access;
    private final TrolleyAssignmentService assignments;
    private final StorageUnitService storage;

    public PlacementService(JdbcTemplate jdbc, StationAccessService access, TrolleyAssignmentService assignments, StorageUnitService storage) {
        this.jdbc = jdbc;
        this.access = access;
        this.assignments = assignments;
        this.storage = storage;
    }

    @Transactional
    public PlacementResult receiveAndPlace(UUID visitId, UUID operatorId, PlacementCommand command) {
        UUID lotId = jdbc.queryForObject("select lot_id from station_visits where id=?", UUID.class, visitId);
        String lotStatus=jdbc.queryForObject("select status from lots where id=? for update", String.class, lotId);
        if(!"DISPATCHED".equals(lotStatus))throw new BusinessRuleException("LOT_NOT_DISPATCHED","The lot is no longer awaiting acceptance");
        List<VisitRow> visits = jdbc.query("""
                select sv.lot_id,sv.station_id from station_visits sv
                join lot_trolley_assignments lta on lta.lot_id=sv.lot_id and lta.released_at is null
                where sv.id=? and sv.status='DISPATCHED' and sv.received_at is null
                for update of sv,lta
                """, (rs, rowNum) -> new VisitRow((UUID) rs.getObject("lot_id"), (UUID) rs.getObject("station_id")), visitId);
        if (visits.isEmpty()) {
            throw new BusinessRuleException("NO_ACTIVE_LOT", "No active trolley assignment exists for this Station Visit");
        }
        VisitRow visit = visits.getFirst();
        access.assertCanOperate(operatorId,visit.stationId());
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if (command.destinationType() == DestinationType.STORAGE) {
            if (command.storageLocationId() == null) throw new BusinessRuleException("STORAGE_REQUIRED", "Storage Location is required");
            storage.assertAvailable(command.storageLocationId());
            UUID occupancyId = UUID.randomUUID();
            jdbc.update("insert into storage_occupancies(id,lot_id,station_id,storage_location_id,stored_by,stored_at) values (?,?,?,?,?,?)",
                    occupancyId, visit.lotId(), visit.stationId(), command.storageLocationId(), operatorId, now);
            jdbc.update("update lots set status='IN_STORAGE',current_location_type='STORAGE',current_location_id=?,version=version+1 where id=?", command.storageLocationId(), visit.lotId());
            jdbc.update("insert into lot_location_events(lot_id,location_type,location_id,actor_id) values (?,'STORAGE',?,?)",
                    visit.lotId(), command.storageLocationId(), operatorId);
        } else {
            if (command.processExecutionId() == null) throw new BusinessRuleException("PROCESS_REQUIRED", "Process execution is required");
            Integer validProcess=jdbc.queryForObject("select count(*) from process_executions where id=? and station_visit_id=?",Integer.class,command.processExecutionId(),visitId);
            if(validProcess==null||validProcess==0)throw new BusinessRuleException("PROCESS_VISIT_MISMATCH","Process execution does not belong to this Station Visit");
            access.assertCanExecute(operatorId,command.processExecutionId());
            jdbc.update("update lots set status='WAITING',waiting_started_at=now(),current_location_type='PROCESS_AREA',current_location_id=?,version=version+1 where id=?", visit.stationId(), visit.lotId());
        }
        String source=jdbc.queryForObject("select t.code from lot_trolley_assignments a join trolleys t on t.id=a.trolley_id where a.lot_id=? and a.released_at is null",String.class,lotId);
        String destination=command.destinationType()==DestinationType.STORAGE
            ? jdbc.queryForObject("select code from storage_locations where id=?",String.class,command.storageLocationId())
            : jdbc.queryForObject("select name from stations where id=?",String.class,visit.stationId());
        assignments.releaseActive(visit.lotId(), operatorId);
        jdbc.update("update station_visits set status='RECEIVED',received_at=?,received_by=?,version=version+1 where id=?", now, operatorId, visitId);
        jdbc.update("update lot_route_entries set status='RECEIVED' where id=(select lot_route_entry_id from station_visits where id=?)",visitId);
        jdbc.update("insert into lot_journey_events(lot_id,station_visit_id,process_execution_id,event_type,occurred_at,actor_id,detail) values (?,?,?,'RECEIVED_AND_PLACED',?,?,jsonb_build_object('destinationType',?::text,'resourceId',?::text,'resource',?::text,'from',?::text,'to',?::text))",visit.lotId(),visitId,command.destinationType()==DestinationType.PROCESS_AREA?command.processExecutionId():null,now,operatorId,command.destinationType().name(),command.destinationType()==DestinationType.STORAGE?command.storageLocationId():command.processExecutionId(),destination,"Trolley "+source,command.destinationType().name()+" - "+destination);
        return new PlacementResult(visit.lotId(), command.destinationType(), now);
    }
    public enum DestinationType { PROCESS_AREA, STORAGE }
    public record PlacementCommand(@NotNull DestinationType destinationType, UUID processExecutionId,
                                   @JsonAlias("storageUnitId") UUID storageLocationId) {}
    public record PlacementResult(UUID lotId, DestinationType destinationType, OffsetDateTime placedAt) {}
    private record VisitRow(UUID lotId, UUID stationId) {}
}
