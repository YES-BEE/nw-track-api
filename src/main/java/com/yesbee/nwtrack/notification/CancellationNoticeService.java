package com.yesbee.nwtrack.notification;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class CancellationNoticeService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public CancellationNoticeService(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Source(UUID lotId, UUID actorId, List<UUID> recipientUserIds, List<UUID> stationIds) {
        public Source {
            Objects.requireNonNull(lotId);
            Objects.requireNonNull(actorId);
            recipientUserIds = List.copyOf(recipientUserIds);
            stationIds = List.copyOf(stationIds);
        }
    }

    public record Notice(Map<String, Object> payload, List<UUID> recipients, List<UUID> stations) {}

    @Transactional(propagation = Propagation.MANDATORY)
    public void queue(UUID lotId, UUID actorId) {
        Source source = new Source(lotId, actorId, eligibleUsers(lotId, null), affectedStations(lotId));
        try {
            jdbc.update("""
                    insert into outbox_events(id,aggregate_type,aggregate_id,aggregate_version,event_type,payload)
                    select ?,'LOT',id,version,'LOT_CANCELLED',?::jsonb from lots where id=? and status='CANCELLED'
                    on conflict do nothing
                    """, UUID.randomUUID(), json.writeValueAsString(source), lotId);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize cancellation event", ex);
        }
    }

    public Optional<Notice> notice(UUID eventId) {
        return source(eventId).flatMap(source -> payload(eventId, source).map(body -> {
            var eligible = Set.copyOf(eligibleUsers(source.lotId(), null));
            return new Notice(body, source.recipientUserIds().stream().filter(eligible::contains).toList(), source.stationIds());
        }));
    }

    public Optional<Map<String, Object>> delivery(UUID eventId, UUID userId, UUID stationId) {
        if (userId == null && stationId == null) return Optional.empty();
        return source(eventId).filter(source -> userId != null
                ? source.recipientUserIds().contains(userId) && !eligibleUsers(source.lotId(), userId).isEmpty()
                : source.stationIds().contains(stationId))
                .flatMap(source -> payload(eventId, source)).map(body -> {
                    if (stationId != null) body.put("destinationStationId", stationId);
                    return body;
                });
    }

    private Optional<Source> source(UUID eventId) {
        return jdbc.queryForList("select payload::text from outbox_events where id=? and event_type='LOT_CANCELLED'",
                String.class, eventId).stream().findFirst().map(value -> {
            try { return json.readValue(value, Source.class); }
            catch (JsonProcessingException ex) { throw new IllegalArgumentException("Invalid cancellation source", ex); }
        });
    }

    private Optional<Map<String, Object>> payload(UUID eventId, Source source) {
        return jdbc.queryForList("""
                select id as "lotId",lot_number as "lotNumber",status as "lotStatus",version,
                 cancelled_at as "cancelledAt",cancellation_reason as reason
                from lots where id=? and status='CANCELLED'
                """, source.lotId()).stream().findFirst().map(row -> {
            var body = new LinkedHashMap<String, Object>(row);
            body.put("eventId", eventId);
            body.put("eventType", "LOT_CANCELLED");
            body.put("actorId", source.actorId());
            body.put("removeFromActiveWork", true);
            body.put("incoming", false);
            body.put("readyForHandoff", false);
            return body;
        });
    }

    private List<UUID> affectedStations(UUID lotId) {
        return jdbc.queryForList("""
                select s.id from stations s where
                 exists(select 1 from station_visits sv where sv.lot_id=? and sv.station_id=s.id)
                 or exists(select 1 from lot_route_entries lr where lr.lot_id=? and lr.station_id=s.id)
                 or exists(select 1 from notifications n where n.event_type<>'LOT_CANCELLED'
                    and n.payload->>'lotId'=? and n.payload->>'destinationStationId'=s.id::text)
                 or exists(select 1 from notification_deliveries d where d.lot_id=? and d.event_type<>'LOT_CANCELLED'
                    and (d.station_id=s.id or d.payload->>'destinationStationId'=s.id::text))
                 or exists(select 1 from outbox_events e where e.aggregate_id=? and e.event_type<>'LOT_CANCELLED'
                    and e.payload->>'destinationStationId'=s.id::text)
                order by s.id
                """, UUID.class, lotId, lotId, lotId.toString(), lotId, lotId);
    }

    /** Cancellation is cleanup, so prior participants and off-shift assignees remain eligible.
     * Cancellation notices themselves never establish involvement or retain revoked manager scope. */
    private List<UUID> eligibleUsers(UUID lotId, UUID candidate) {
        return jdbc.queryForList(eligibleUsersSql("?", "?::uuid") + " order by u.id", UUID.class, lotId, candidate, candidate);
    }

    /** SQL expressions are internal query aliases/placeholders, never request values. */
    private static String eligibleUsersSql(String lotId, String candidate) {
        return """
                with chosen as (
                 select candidate_lot.id,candidate_lot.created_by,candidate_style.created_by style_owner
                 from lots candidate_lot join styles candidate_style on candidate_style.id=candidate_lot.style_id
                 where candidate_lot.id=%s
                ), involved(user_id) as (
                 select created_by from chosen union select style_owner from chosen
                 union select n.recipient_user_id from notifications n where n.event_type<>'LOT_CANCELLED'
                  and n.payload->>'lotId'=(select id::text from chosen)
                 union select d.recipient_user_id from notification_deliveries d
                  where d.lot_id=(select id from chosen) and d.event_type<>'LOT_CANCELLED'
                 union select a.user_id from user_process_assignments a join processes p on p.id=a.process_id
                  join stations s on s.id=p.station_id join process_executions pe on pe.process_id=p.id
                  join station_visits sv on sv.id=pe.station_visit_id
                  where sv.lot_id=(select id from chosen) and p.active and s.active
                 union select a.user_id from station_visits sv
                  join lot_route_entries lr on lr.id=sv.lot_route_entry_id
                  join processes p on p.station_id=sv.station_id
                  join stations s on s.id=sv.station_id join user_process_assignments a on a.process_id=p.id
                  where sv.lot_id=(select id from chosen) and sv.station_id<>lr.station_id and p.active and s.active
                 union select e.actor_id from process_state_events e join process_executions pe on pe.id=e.process_execution_id
                  join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=(select id from chosen)
                 union select e.actor_id from lot_location_events e where e.lot_id=(select id from chosen)
                 union select actor.user_id from lot_trolley_assignments a
                  cross join lateral (values (a.linked_by),(a.released_by)) actor(user_id)
                  where a.lot_id=(select id from chosen)
                 union select actor.user_id from storage_occupancies o
                  cross join lateral (values (o.stored_by),(o.retrieved_by)) actor(user_id)
                  where o.lot_id=(select id from chosen)
                 union select actor.user_id from process_machine_usage pmu
                  join process_executions pe on pe.id=pmu.process_execution_id join station_visits sv on sv.id=pe.station_visit_id
                  cross join lateral (values (pmu.started_by),(pmu.completed_by)) actor(user_id)
                  where sv.lot_id=(select id from chosen)
                 union select al.actor_id from audit_log al where al.object_id=(select id from chosen)
                  or al.object_id in(select id from station_visits where lot_id=(select id from chosen))
                  or al.object_id in(select pe.id from process_executions pe join station_visits sv on sv.id=pe.station_visit_id
                    where sv.lot_id=(select id from chosen))
                )
                select distinct u.id from users u join user_roles ur on ur.user_id=u.id join roles r on r.id=ur.role_id
                where u.enabled and u.initial_password_expires_at is null and r.active and (r.pc_access or r.pad_access)
                 and exists(select 1 from role_permissions rp where rp.role_id=r.id and rp.permission='READ')
                 and (%s is null or u.id=%s)
                 and (u.id in(select user_id from involved)
                  or r.code in ('NW','ADMIN_IT','PRODUCTION_MANAGER','TOP_MANAGER')
                  or (r.code='SUPERVISOR' and exists(select 1 from role_modules rm join app_modules m on m.key=rm.module_key
                    where rm.role_id=r.id and m.active and m.key in ('dashboard','reports'))))
                """.formatted(lotId, candidate, candidate);
    }

    /** Project safe history before Pages applies search, totals and pagination (aliases n and l). */
    String historyPayloadSql() {
        return """
                case when n.event_type<>'LOT_CANCELLED' then n.payload
                when exists(select 1 from outbox_events e where e.id=n.source_event_id
                 and e.event_type='LOT_CANCELLED' and e.aggregate_id=l.id
                 and e.id::text=n.payload->>'eventId' and e.payload->>'lotId'=l.id::text
                 and e.payload->'recipientUserIds' @> jsonb_build_array(n.recipient_user_id::text)
                 and exists(%s)) then n.payload
                else jsonb_build_object('eventId',n.payload->'eventId','eventType','LOT_CANCELLED',
                 'lotId',n.payload->'lotId','removeFromActiveWork',true,'detailsUnavailable',true) end
                """.formatted(eligibleUsersSql("l.id", "n.recipient_user_id"));
    }
}
