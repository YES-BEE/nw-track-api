package com.yesbee.nwtrack.notification;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yesbee.nwtrack.shared.ApiPage;
import com.yesbee.nwtrack.shared.LotStatusFilter;
import com.yesbee.nwtrack.shared.Pages;
import com.yesbee.nwtrack.workflow.LotProgressSql;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Isolation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.UUID;

@Service
public class NotificationService {
    private static final TypeReference<Map<String, Object>> PAYLOAD_TYPE = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final SimpMessagingTemplate messaging;
    private final CancellationNoticeService cancellations;

    public NotificationService(JdbcTemplate jdbc, ObjectMapper json, SimpMessagingTemplate messaging,
            CancellationNoticeService cancellations) {
        this.jdbc = jdbc;
        this.json = json;
        this.messaging = messaging;
        this.cancellations = cancellations;
    }

    public record Target(UUID lotId, UUID stationId, UUID visitId, UUID executionId, UUID processId,
                         int routeSequence, long executionVersion, String processStatus,
                         int currentRouteSequence, String lotStatus, boolean active) {}

    private record RouteChangeDetails(UUID styleRevisionId, String reason) {
        static RouteChangeDetails from(Map<String, Object> source) {
            Object reason = source.get("reason");
            if (reason != null && !(reason instanceof String)) {
                throw new IllegalArgumentException("Route-change reason must be a string");
            }
            return new RouteChangeDetails(uuid(source, "styleRevisionId"), (String) reason);
        }

        void addTo(Map<String, Object> payload) {
            if (styleRevisionId != null) payload.put("styleRevisionId", styleRevisionId);
            if (reason != null) payload.put("reason", reason);
        }
    }

    public Optional<Target> target(String type, Map<String, Object> source) {
        UUID lotId = uuid(source, "lotId");
        if (lotId == null) return Optional.empty();
        return jdbc.query("""
                select l.id,sv.station_id,sv.id,pe.id,pe.process_id,lr.sequence_no,pe.version,pe.status,l.current_route_sequence,l.status,p.active and s.active
                from lots l join station_visits sv on sv.lot_id=l.id
                join lot_route_entries lr on lr.id=sv.lot_route_entry_id
                join process_executions pe on pe.station_visit_id=sv.id
                join processes p on p.id=pe.process_id join stations s on s.id=sv.station_id
                where l.id=? and l.status not in ('COMPLETED','CANCELLED') and lr.sequence_no>=l.current_route_sequence
                 and pe.status not in ('COMPLETED','SKIPPED','CANCELLED')
                order by lr.sequence_no,pe.sequence_no,pe.id limit 1
                """, (rs, n) -> new Target(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getObject(4, UUID.class), rs.getObject(5, UUID.class),
                rs.getInt(6), rs.getLong(7), rs.getString(8), rs.getInt(9), rs.getString(10), rs.getBoolean(11)), lotId)
                .stream().findFirst().filter(Target::active).filter(t -> switch (type) {
            case "WORK_READY" -> "PENDING".equals(t.processStatus()) && t.executionId().equals(uuid(source, "executionId"))
                    && t.stationId().equals(uuid(source, "destinationStationId"))
                    && source.get("executionVersion") instanceof Number v && v.longValue() == t.executionVersion()
                    && (Boolean.TRUE.equals(source.get("readyForHandoff"))
                        ? t.routeSequence()>t.currentRouteSequence() && "READY_FOR_DISPATCH".equals(t.lotStatus())
                        : t.routeSequence()==t.currentRouteSequence());
            case "INCOMING_LOT" -> "PENDING".equals(t.processStatus()) && "DISPATCHED".equals(t.lotStatus())
                    && (uuid(source, "visitId") == null || t.visitId().equals(uuid(source, "visitId")))
                    && (uuid(source, "currentProcessExecutionId") == null || t.executionId().equals(uuid(source, "currentProcessExecutionId")))
                    && t.stationId().equals(uuid(source, "destinationStationId"));
            case "LOT_UPDATED", "STYLE_ROUTE_CHANGED" -> true;
            default -> throw new IllegalArgumentException("Unsupported lot event type: " + type);
        });
    }

    /** Persist the notification and its transport intent in the caller's event transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void prepare(UUID eventId, String type, Map<String, Object> source) {
        if ("LOT_CANCELLED".equals(type)) {
            cancellations.notice(eventId).ifPresent(notice -> {
                for (UUID user : notice.recipients()) enqueue(eventId, type, null, null, user, notice.payload());
                for (UUID station : notice.stations()) {
                    var body = new LinkedHashMap<>(notice.payload());
                    body.put("destinationStationId", station);
                    enqueue(eventId, type, null, station, null, body);
                }
            });
            return;
        }
        if (uuid(source, "lotId") == null) {
            UUID station = uuid(source, "destinationStationId");
            if (station == null) throw new IllegalArgumentException("Event requires a lot or destination station");
            var body = new LinkedHashMap<>(source);
            body.put("eventId", eventId);
            body.put("eventType", type);
            for (UUID user : recipients(station, null)) enqueue(eventId, type, null, station, user, body);
            enqueue(eventId, type, null, station, null, body);
            return;
        }
        target(type, source).ifPresent(t -> {
            Map<String, Object> body = stationPayload(t, eventId, type, source);
            for (UUID user : recipients(t.stationId(), t.processId())) enqueue(eventId, type, t, t.stationId(), user, body);
            enqueue(eventId, type, t, t.stationId(), null, body);
        });
    }

    private List<UUID> recipients(UUID station, UUID process) {
        return jdbc.queryForList("""
                select distinct u.id from users u join user_process_assignments a on a.user_id=u.id
                join processes p on p.id=a.process_id join stations s on s.id=p.station_id
                join user_roles ur on ur.user_id=u.id join roles r on r.id=ur.role_id
                where p.station_id=? and (?::uuid is null or p.id=?) and a.active_on_shift
                 and p.active and s.active and u.enabled and r.active and (r.pc_access or r.pad_access)
                 and u.initial_password_expires_at is null
                 and exists(select 1 from role_permissions rp where rp.role_id=r.id and rp.permission='READ')
                """, UUID.class, station, process, process);
    }

    private void enqueue(UUID eventId, String type, Target t, UUID station, UUID user, Map<String, Object> body) {
        String serialized = writePayload(body);
        if (user != null) jdbc.update("""
                insert into notifications(id,recipient_user_id,event_type,payload,source_event_id)
                values (?,?,?,?::jsonb,?) on conflict do nothing
                """, UUID.randomUUID(), user, type, serialized, eventId);
        jdbc.update("""
                insert into notification_deliveries(id,source_event_id,delivery_key,recipient_user_id,station_id,
                 lot_id,visit_id,execution_id,event_type,payload)
                values (?,?,?,?,?,?,?,?,?,?::jsonb) on conflict do nothing
                """, UUID.randomUUID(), eventId, user == null ? "station:" + station : "user:" + user,
                user, user == null ? station : null, t == null ? uuid(body, "lotId") : t.lotId(), t == null ? null : t.visitId(),
                t == null ? null : t.executionId(), type, serialized);
    }

    public Optional<Map<String, Object>> deliveryPayload(UUID user, String type, Map<String, Object> saved) {
        if ("LOT_CANCELLED".equals(type)) {
            return cancellations.delivery(uuid(saved, "eventId"), user, user == null ? uuid(saved, "destinationStationId") : null)
                    .filter(body -> Objects.equals(uuid(body, "lotId"), uuid(saved, "lotId")));
        }
        if (uuid(saved, "lotId") == null) return user == null || recipients(uuid(saved, "destinationStationId"), null).contains(user)
                ? Optional.of(saved) : Optional.empty();
        return target(type, saved)
                .filter(t -> matchesOriginalTarget(t, saved))
                .filter(t -> user == null || recipients(t.stationId(), t.processId()).contains(user))
                .map(t -> stationPayload(t, uuid(saved, "eventId"), type, saved));
    }

    private boolean matchesOriginalTarget(Target target, Map<String, Object> saved) {
        return target.visitId().equals(uuid(saved, "visitId"))
                && target.executionId().equals(uuid(saved, "executionId"))
                && target.stationId().equals(uuid(saved, "destinationStationId"))
                && target.processId().equals(uuid(saved, "processId"));
    }

    public void send(UUID user, UUID station, Map<String, Object> body) {
        if (user == null) messaging.convertAndSend("/topic/stations/" + station, (Object) body);
        else messaging.convertAndSendToUser(jdbc.queryForObject("select username from users where id=? and enabled", String.class, user), "/queue/events", body);
    }

    private Map<String, Object> stationPayload(Target t, UUID eventId, String type, Map<String, Object> source) {
        var body = new LinkedHashMap<String, Object>(jdbc.queryForMap("""
                select l.id as "lotId",l.lot_number as "lotNumber",l.status as "lotStatus",l.quantity,l.version,
                 l.created_at as "createdAt",l.completed_at as "completedAt",l.cancelled_at as "cancelledAt",
                 l.current_location_type as "currentLocationType",l.current_location_id as "currentLocationId",
                 s.id as "styleId",s.style_number as "styleNumber",sv.id as "visitId",
                 st.id as "destinationStationId",st.code as "destinationStation",st.name as "destinationStationName",
                 lr.sequence_no as "routeSequence",lr.sequence_no as "currentStepSequence",
                 st.id as "currentStepStationId",st.code as "currentStepStationCode",st.name as "currentStepStationName",
                 lr.id as "currentStepId",lr.status as "currentStepStatus",
                 tr.id as "trolleyId",tr.code as "trolleyCode",
                 sl.name as "storageUnitName",sl.code as "storageUnitCode",sa.name as "storageAreaName",sa.code as "storageAreaCode"
                from lots l join styles s on s.id=l.style_id join station_visits sv on sv.lot_id=l.id
                join lot_route_entries lr on lr.id=sv.lot_route_entry_id join stations st on st.id=sv.station_id
                left join lot_trolley_assignments a on a.lot_id=l.id and a.released_at is null
                left join trolleys tr on tr.id=a.trolley_id
                left join storage_locations sl on l.current_location_type='STORAGE' and sl.id=l.current_location_id
                left join storage_areas sa on sa.id=sl.storage_area_id where l.id=? and sv.id=?
                """, t.lotId(), t.visitId()));
        body.putAll(jdbc.queryForMap("select route_progress.progress_percent as \"progressPercent\","
                + "route_progress.completed_route_steps as \"completedRouteSteps\",route_progress.total_route_steps as \"totalRouteSteps\""
                + " from lots l " + LotProgressSql.JOIN + " where l.id=?", t.lotId()));
        Map<String, Object> item = execution(t.executionId());
        body.put("processExecutions", List.of(item));
        body.put("executionId", t.executionId());
        body.put("executionVersion", t.executionVersion());
        body.put("processId", t.processId());
        body.put("currentProcessExecutionId", t.executionId());
        body.put("currentProcessId", t.processId());
        body.put("currentProcessName", item.get("name"));
        body.put("currentProcessCode", item.get("code"));
        body.put("currentProcessStatus", item.get("status"));
        body.put("currentProcessNfcMode", item.get("nfc_mode"));
        body.put("currentProcessQuality", item.get("quality"));
        body.put("currentProcessReason", item.get("reason"));
        body.put("eventId", eventId);
        body.put("eventType", type);
        if ("STYLE_ROUTE_CHANGED".equals(type)) RouteChangeDetails.from(source).addTo(body);
        body.put("readyForHandoff", "WORK_READY".equals(type) && Boolean.TRUE.equals(source.get("readyForHandoff")));
        body.put("incoming", "INCOMING_LOT".equals(type));
        body.put("currentMachineId", null);
        body.put("currentMachineName", null);
        if ("PROCESS_AREA".equals(body.get("currentLocationType"))) jdbc.query("""
                select m.id,m.name from process_machine_usage u join machines m on m.id=u.machine_id
                where u.process_execution_id=? and u.completed_at is null
                """, rs -> { body.put("currentMachineId", rs.getObject(1)); body.put("currentMachineName", rs.getString(2)); }, t.executionId());
        return body;
    }

    private Map<String, Object> execution(UUID id) {
        return executionIfPresent(id).orElseThrow(() -> new IllegalStateException("Target execution no longer exists"));
    }

    private Optional<Map<String, Object>> executionIfPresent(UUID id) {
        return jdbc.queryForList("""
                select pe.id,pe.process_id,p.code,p.name,p.quality,p.nfc_mode,pe.sequence_no,pe.status,
                 pe.started_at,pe.completed_at,pe.cancelled_at,pe.reason,pe.version
                from process_executions pe join processes p on p.id=pe.process_id where pe.id=?
                """, id).stream().findFirst();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApiPage<Map<String, Object>> mine(UUID recipient, List<String> statuses) {
        LotStatusFilter filter = LotStatusFilter.parse(statuses);
        List<Object> parameters = new ArrayList<>();
        parameters.add(recipient);
        parameters.addAll(filter.values());
        return Pages.query(jdbc, """
                select n.id,n.event_type,%s as payload,n.created_at,n.delivered_at,l.status current_lot_status
                from notifications n left join lots l on l.id::text=n.payload->>'lotId'
                where n.recipient_user_id=? and
                """.formatted(cancellations.historyPayloadSql()) + filter.predicate("l.status") + " order by n.created_at desc,n.id", parameters.toArray()).map(row -> {
            Map<String, Object> payload = readPayload(row.get("payload").toString());
            if ("LOT_CANCELLED".equals(row.get("event_type"))) {
                Optional<Map<String, Object>> notice = cancellations.delivery(uuid(payload, "eventId"), recipient, null)
                        .filter(body -> Objects.equals(uuid(body, "lotId"), uuid(payload, "lotId")));
                if (notice.isEmpty()) {
                    var redacted = new LinkedHashMap<String, Object>();
                    redacted.put("eventId", payload.get("eventId"));
                    redacted.put("eventType", "LOT_CANCELLED");
                    redacted.put("lotId", payload.get("lotId"));
                    redacted.put("removeFromActiveWork", true);
                    redacted.put("detailsUnavailable", true);
                    row.put("payload", redacted);
                } else row.put("payload", notice.get());
                row.remove("current_lot_status");
                return row;
            }
            if (row.get("current_lot_status") != null) payload.put("lotStatus", row.get("current_lot_status"));
            UUID id = uuid(payload, "executionId");
            String eventType = row.get("event_type").toString();
            Optional<Target> current = id == null ? Optional.empty()
                    : target(eventType, payload).filter(t -> matchesOriginalTarget(t, payload));
            // History keeps its original execution; it cannot become another station's live card.
            if (id != null) {
                Map<String, Object> item = executionIfPresent(id).orElseGet(() -> executionSnapshot(payload, id));
                UUID processId = uuid(item, "process_id");
                boolean readable = processId != null && canReadProcess(recipient, processId);
                if (readable) {
                    current.ifPresent(t -> payload.putAll(stationPayload(t, uuid(payload, "eventId"), eventType, payload)));
                } else {
                    payload.keySet().removeIf(key -> key.startsWith("currentProcess") || key.startsWith("currentMachine"));
                }
                payload.put("processExecutions", readable ? List.of(item) : List.of());
                payload.put("currentProcessStatus", readable ? item.get("status") : null);
                payload.put("currentProcessReason", readable ? item.get("reason") : null);
            } else if (uuid(payload, "lotId") != null) {
                payload.keySet().removeIf(key -> key.startsWith("currentProcess") || key.startsWith("currentMachine"));
                payload.put("processExecutions", List.of());
            }
            // Phase flags are assigned last so live projection cannot resurrect an obsolete alert.
            if (uuid(payload, "lotId") != null) {
                payload.put("historical", current.isEmpty());
                if (current.isEmpty()) {
                    payload.put("incoming", false);
                    payload.put("readyForHandoff", false);
                }
            }
            payload.keySet().removeIf(key -> key.startsWith("nextProcess") || key.startsWith("nextStep"));
            row.remove("current_lot_status");
            row.put("payload", payload);
            return row;
        });
    }

    private Map<String, Object> executionSnapshot(Map<String, Object> payload, UUID id) {
        if (payload.get("processExecutions") instanceof List<?> snapshots) {
            for (Object entry : snapshots) {
                if (entry instanceof Map<?, ?> snapshot) {
                    var item = new LinkedHashMap<String, Object>();
                    snapshot.forEach((key, value) -> { if (key instanceof String name) item.put(name, value); });
                    if (id.equals(uuid(item, "id"))) return item;
                }
            }
        }
        return Map.of();
    }

    private boolean canReadProcess(UUID recipient, UUID processId) {
        return jdbc.queryForObject("""
                select exists(select 1 from user_process_assignments a join processes p on p.id=a.process_id
                 join stations s on s.id=p.station_id where a.user_id=? and p.id=? and p.active and s.active)
                 or exists(select 1 from user_roles ur join roles r on r.id=ur.role_id
                  where ur.user_id=? and r.code in ('NW','ADMIN_IT','PRODUCTION_MANAGER','TOP_MANAGER'))
                """, Boolean.class, recipient, processId, recipient);
    }

    /** Trusted route-wide projection; delivery paths use stationPayload instead. */
    public Map<String, Object> currentPayload(Map<String, Object> source) {
        var payload = new LinkedHashMap<>(source);
        UUID lot = uuid(source, "lotId");
        if (lot == null) return payload;
        payload.putAll(jdbc.queryForMap("select l.status as \"lotStatus\",l.version," + LotProgressSql.columns(true)
                + " from lots l " + LotProgressSql.JOIN + " where l.id=?", lot));
        UUID visit = jdbc.queryForObject("""
                select sv.id from station_visits sv join lots l on l.id=sv.lot_id
                join lot_route_entries lr on lr.id=sv.lot_route_entry_id where l.id=? and lr.sequence_no=l.current_route_sequence
                """, UUID.class, lot);
        payload.put("processExecutions", jdbc.queryForList("select pe.* from process_executions pe where pe.station_visit_id=? order by pe.sequence_no,pe.id", visit));
        return readPayload(writePayload(payload));
    }

    @Transactional public void lotUpdated(UUID lotId) { createAndPrepare("LOT_UPDATED", Map.of("lotId", lotId)); }
    @Transactional public void incoming(UUID stationId, Map<String, Object> payload) { stationEvent(stationId, "INCOMING_LOT", payload); }
    @Transactional public void stationEvent(UUID stationId, String type, Map<String, Object> payload) {
        var source = new LinkedHashMap<>(payload);
        source.put("destinationStationId", stationId);
        createAndPrepare(type, source);
    }

    private void createAndPrepare(String type, Map<String, Object> source) {
        UUID id = UUID.randomUUID();
        UUID aggregate = uuid(source, "lotId");
        if (aggregate == null) aggregate = uuid(source, "destinationStationId");
        jdbc.update("""
                insert into outbox_events(id,aggregate_type,aggregate_id,aggregate_version,event_type,payload,published_at)
                values (?,'NOTIFICATION',?,1,?,?::jsonb,now())
                """, id, aggregate, type, writePayload(source));
        prepare(id, type, source);
    }

    public Map<String, Object> readPayload(String body) {
        try { return json.readValue(body, PAYLOAD_TYPE); }
        catch (JsonProcessingException ex) { throw new IllegalArgumentException("Cannot read notification payload", ex); }
    }
    public String writePayload(Map<String, Object> payload) {
        try { return json.writeValueAsString(payload); }
        catch (JsonProcessingException ex) { throw new IllegalArgumentException("Cannot write notification payload", ex); }
    }
    public static UUID uuid(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        return value == null ? null : value instanceof UUID id ? id : UUID.fromString(value.toString());
    }
}
