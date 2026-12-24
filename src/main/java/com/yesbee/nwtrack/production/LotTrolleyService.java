package com.yesbee.nwtrack.production;

import com.yesbee.nwtrack.shared.BusinessRuleException;
import com.yesbee.nwtrack.workflow.OperationsService;
import com.yesbee.nwtrack.workflow.TrolleyAssignmentService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class LotTrolleyService {
    private static final Set<String> EDITABLE_STATUSES = Set.of("READY", "AT_STATION", "READY_FOR_DISPATCH");
    private final JdbcTemplate jdbc;
    private final OperationsService operations;
    private final TrolleyAssignmentService assignments;
    private final com.yesbee.nwtrack.auth.AccessPolicy access;

    public LotTrolleyService(JdbcTemplate jdbc, OperationsService operations, TrolleyAssignmentService assignments, com.yesbee.nwtrack.auth.AccessPolicy access) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.assignments = assignments;
        this.access = access;
    }

    private Map<String, Object> lockLot(UUID lotId) {
        return jdbc.queryForMap("select status,current_location_type,current_location_id from lots where id=? for update", lotId);
    }

    private void requireEditable(Map<String, Object> lot) {
        if (!EDITABLE_STATUSES.contains(lot.get("status"))) {
            throw new BusinessRuleException("TROLLEY_MAPPING_NOT_ALLOWED",
                    "Trolley mapping requires a ready Lot or a Lot waiting at a Station");
        }
    }

    @Transactional
    public void assign(UUID lotId, UUID trolleyId, UUID actorId) {
        assign(lotId, trolleyId, actorId, false);
    }

    @Transactional
    public void assign(UUID lotId, UUID trolleyId, UUID actorId, boolean styleConfigurator) {
        Map<String, Object> before = lockLot(lotId);
        if (!access.global(actorId) && ("READY".equals(before.get("status")) || styleConfigurator)) {
            UUID zero = jdbc.queryForObject("select id from stations where is_station_zero and active", UUID.class);
            access.station(actorId, zero, true);
        }
        if (styleConfigurator && "DISPATCHED".equals(before.get("status"))) {
            replaceBeforeAcceptance(lotId, trolleyId, actorId);
            return;
        }
        requireEditable(before);
        if (styleConfigurator && !"READY".equals(before.get("status"))) {
            throw new BusinessRuleException("TROLLEY_MAPPING_NOT_ALLOWED",
                    "Style Configurator can link READY Lots or replace an initial dispatched trolley");
        }
        operations.linkTrolley(lotId, trolleyId, actorId);
        rememberLocation(lotId, before.get("current_location_type"), before.get("current_location_id"));
        if (styleConfigurator) {
            operations.dispatch(lotId, actorId);
        }
    }

    private void replaceBeforeAcceptance(UUID lotId, UUID replacementId, UUID actorId) {
        var visits = jdbc.queryForList("""
                select sv.id from station_visits sv
                join lots l on l.id=sv.lot_id
                join lot_route_entries lr on lr.id=sv.lot_route_entry_id
                where l.id=? and lr.sequence_no=l.current_route_sequence
                 and sv.status='DISPATCHED' and sv.received_at is null
                 and not exists(select 1 from station_visits accepted where accepted.lot_id=l.id
                     and (accepted.received_at is not null
                          or accepted.status in ('RECEIVED','ACTIVE','READY_FOR_DISPATCH','COMPLETED')))
                for update of sv
                """, lotId);
        if (visits.isEmpty()) {
            throw new BusinessRuleException("TROLLEY_REASSIGNMENT_NOT_ALLOWED",
                    "Trolley replacement is allowed only before the first Station acceptance");
        }
        var active = jdbc.queryForList("""
                select id,trolley_id,previous_location_type,previous_location_id
                from lot_trolley_assignments where lot_id=? and released_at is null for update
                """, lotId);
        if (active.size() != 1) {
            throw new BusinessRuleException("NO_ACTIVE_TROLLEY", "A valid active trolley assignment is required");
        }
        var previous = active.getFirst();
        UUID oldId = (UUID) previous.get("trolley_id");
        if (oldId.equals(replacementId)) {
            return;
        }
        // A consistent order also serializes attempts to exchange two trolleys.
        jdbc.queryForList("select id from trolleys where id in (?,?) order by id for update", oldId, replacementId);
        Boolean available = jdbc.queryForObject("select active from trolleys where id=?", Boolean.class, replacementId);
        if (!Boolean.TRUE.equals(available)) {
            throw new BusinessRuleException("TROLLEY_INACTIVE", "Replacement trolley is inactive");
        }
        if (jdbc.queryForObject("select count(*) from lot_trolley_assignments where trolley_id=? and released_at is null",
                Integer.class, replacementId) != 0) {
            throw new BusinessRuleException("TROLLEY_OCCUPIED", "Replacement trolley is already assigned");
        }
        assignments.releaseActive(lotId, actorId);
        operations.linkTrolley(lotId, replacementId, actorId);
        rememberLocation(lotId, previous.get("previous_location_type"), previous.get("previous_location_id"));
        jdbc.update("""
                insert into audit_log(actor_id,action,object_type,object_id,outcome,detail)
                values (?,'TROLLEY_REASSIGNED','LOT',?,'SUCCESS',
                        jsonb_build_object('oldTrolleyId',?::text,'newTrolleyId',?::text))
                """, actorId, lotId, oldId.toString(), replacementId.toString());
    }

    private void rememberLocation(UUID lotId, Object type, Object locationId) {
        jdbc.update("""
                update lot_trolley_assignments set previous_location_type=?,previous_location_id=?
                where lot_id=? and released_at is null
                """, type, locationId, lotId);
    }

    @Transactional
    public void unassign(UUID lotId, UUID actorId) {
        Map<String, Object> before = lockLot(lotId);
        if (!access.global(actorId) && "READY".equals(before.get("status"))) {
            UUID zero = jdbc.queryForObject("select id from stations where is_station_zero and active", UUID.class);
            access.station(actorId, zero, true);
        }
        requireEditable(before);
        var active = jdbc.queryForList("""
                select trolley_id,previous_location_type,previous_location_id from lot_trolley_assignments
                where lot_id=? and released_at is null for update
                """, lotId);
        if (active.isEmpty()) {
            return;
        }
        var assignment = active.getFirst();
        Object type = assignment.get("previous_location_type");
        Object locationId = assignment.get("previous_location_id");
        if (type == null && !"READY".equals(before.get("status"))) {
            locationId = jdbc.queryForObject("""
                    select lr.station_id from lot_route_entries lr join lots l on l.id=lr.lot_id
                    where l.id=? and lr.sequence_no=l.current_route_sequence
                    """, UUID.class, lotId);
            type = "PROCESS_AREA";
        }
        UUID trolleyId = (UUID) assignment.get("trolley_id");
        assignments.releaseActive(lotId, actorId);
        jdbc.update("update lots set current_location_type=?,current_location_id=?,version=version+1 where id=?",
                type, locationId, lotId);
        jdbc.update("""
                insert into lot_location_events(lot_id,location_type,location_id,actor_id,detail)
                values (?,?,?,?,jsonb_build_object('action','TROLLEY_UNASSIGNED','trolleyId',?::text))
                """, lotId, type == null ? "UNASSIGNED" : type, locationId, actorId, trolleyId.toString());
    }
}
