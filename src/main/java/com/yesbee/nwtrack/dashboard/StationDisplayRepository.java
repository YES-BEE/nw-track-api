package com.yesbee.nwtrack.dashboard;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yesbee.nwtrack.auth.AccessPolicy;
import com.yesbee.nwtrack.shared.ApiPage;
import com.yesbee.nwtrack.shared.Pages;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

import static com.yesbee.nwtrack.dashboard.StationDisplay.*;

@Repository
public class StationDisplayRepository {
    static final int ALERT_LIMIT = 10;
    private static final String DELAYED = "queue='CURRENT' and process_status in ('IN_PROGRESS','PAUSED','BLOCKED') and delay_seconds>0";
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate queries;
    private final AccessPolicy access;
    private final ObjectMapper json;

    public StationDisplayRepository(JdbcTemplate jdbc, AccessPolicy access, ObjectMapper json) {
        this.jdbc = jdbc;
        this.queries = new NamedParameterJdbcTemplate(jdbc);
        this.access = access;
        this.json = json;
    }

    OffsetDateTime snapshot() {
        return jdbc.queryForObject("select transaction_timestamp()", OffsetDateTime.class);
    }

    Station station(UUID id) {
        var stations = jdbc.query("select id,code,name from stations where id=?",
                (rs, row) -> new Station(id, rs.getString("code"), rs.getString("name")), id);
        if (stations.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Station not found");
        access.analyticsStation(id);
        return stations.getFirst();
    }

    StyleScope scope(UUID style) {
        if (style == null) return new StyleScope(null, null, null, "All styles");
        var scopes = jdbc.query("select s.style_number from styles s where s.id=? and " + access.analyticsStylePredicate("s"),
                (rs, row) -> new StyleScope(style, rs.getString(1), rs.getString(1), rs.getString(1)), style);
        if (scopes.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Style not found or unavailable");
        return scopes.getFirst();
    }

    private String source() {
        return StationDisplaySql.SOURCE.replace("/*visibility*/", access.analyticsLotPredicate("l.id"));
    }

    private MapSqlParameterSource parameters(UUID station, UUID style, OffsetDateTime snapshot) {
        return new MapSqlParameterSource().addValue("station", station).addValue("style", style)
                .addValue("snapshot", snapshot);
    }

    Summary summary(UUID station, UUID style, OffsetDateTime snapshot) {
        var totals=queries.query(source()+"""
            select quantity_unit,coalesce(sum(quantity),0) target,
              coalesce(sum(quantity) filter(where station_outcome='COMPLETED'),0) completed,
              coalesce(sum(quantity) filter(where station_outcome='SKIPPED'),0) skipped,
              coalesce(sum(quantity) filter(where station_outcome='PENDING'),0) pending
            from eligible group by quantity_unit order by quantity_unit nulls last
            """,parameters(station,style,snapshot),(rs,row)->new UnitTotal(rs.getString("quantity_unit"),rs.getBigDecimal("target"),rs.getBigDecimal("completed"),rs.getBigDecimal("skipped"),rs.getBigDecimal("pending")));
        return queries.queryForObject(source() + """
            select coalesce(sum(quantity),0) target,
              coalesce(sum(quantity) filter(where station_outcome='COMPLETED'),0) completed,
              coalesce(sum(quantity) filter(where station_outcome='SKIPPED'),0) skipped,
              coalesce(sum(quantity) filter(where station_outcome='PENDING'),0) pending,
              count(*) filter(where quantity is null) unknown_quantity,
              count(*) filter(where queue='CURRENT' and process_status='IN_PROGRESS' and current_location_type<>'STORAGE') in_process,
              count(*) filter(where %s) delayed from eligible
            """.formatted(DELAYED), parameters(station, style, snapshot), (rs, row) ->
                new Summary(totals.size()>1?null:rs.getBigDecimal("target"), totals.size()>1?null:rs.getBigDecimal("completed"), totals.size()>1?null:rs.getBigDecimal("skipped"),
                        totals.size()>1?null:rs.getBigDecimal("pending"), rs.getLong("unknown_quantity"), rs.getLong("in_process"), rs.getLong("delayed"),totals));
    }

    Alerts alerts(UUID station, UUID style, OffsetDateTime snapshot, long total) {
        List<DelayedLot> lots = queries.query(source() + "select id,lot_number,delay_seconds from eligible where "
                        + DELAYED + " order by delay_seconds desc,lot_number,id limit " + ALERT_LIMIT,
                parameters(station, style, snapshot), (rs, row) ->
                        new DelayedLot(rs.getObject("id", UUID.class), rs.getString("lot_number"), rs.getLong("delay_seconds")));
        return new Alerts(total, lots, total > lots.size());
    }

    ApiPage<Lot> lots(UUID station, UUID style, Queue queue, boolean delayed, Pages.Options options, OffsetDateTime snapshot) {
        var params = parameters(station, style, snapshot).addValue("queue", queue.name())
                .addValue("search", options.search()).addValue("limit", options.size()).addValue("offset", options.offset());
        String where = " from eligible e where queue=:queue" + (delayed ? " and (" + DELAYED + ")" : "")
                + " and (:search='' or strpos(lower(lot_number),lower(:search))>0 or strpos(lower(style_number),lower(:search))>0)";
        long total = queries.queryForObject(source() + "select count(*)" + where, params, Long.class);
        List<Lot> items = queries.query(source() + "select e.*" + where
                        + " order by " + (delayed ? "delay_seconds desc," : "")
                        + "coalesce(dispatched_at,received_at,created_at),id limit :limit offset :offset",
                params, (rs, row) -> lot(rs, snapshot));
        return new ApiPage<>(items, options.page(), options.size(), total);
    }

    private Lot lot(ResultSet rs, OffsetDateTime snapshot) throws SQLException {
        Queue queue = Queue.valueOf(rs.getString("queue"));
        String processStatus = rs.getString("process_status");
        String locationType = rs.getString("current_location_type");
        String workStatus = "STORAGE".equals(locationType) ? "STORED"
                : queue == Queue.INCOMING ? "IN_TRANSIT"
                : queue == Queue.READY_TO_DISPATCH ? "READY_TO_DISPATCH"
                : "PENDING".equals(processStatus) ? "WAITING" : processStatus;
        Long planned = nullableLong(rs, "planned_duration_seconds");
        Long elapsed = nullableLong(rs, "active_elapsed_seconds");
        BigDecimal percent = planned == null || elapsed == null ? null
                : BigDecimal.valueOf(elapsed).multiply(BigDecimal.valueOf(100))
                    .divide(BigDecimal.valueOf(planned), 2, RoundingMode.HALF_UP);
        OffsetDateTime waitingSince = "STORED".equals(workStatus) ? rs.getObject("stored_at", OffsetDateTime.class) : switch (queue) {
            case INCOMING -> rs.getObject("dispatched_at", OffsetDateTime.class);
            case READY_TO_DISPATCH -> rs.getObject("resolved_at", OffsetDateTime.class);
            case CURRENT -> "WAITING".equals(workStatus)
                    ? later(rs.getObject("received_at", OffsetDateTime.class), rs.getObject("pending_since", OffsetDateTime.class))
                    : "PAUSED".equals(workStatus) || "BLOCKED".equals(workStatus) ? rs.getObject("state_since", OffsetDateTime.class) : null;
        };
        Long waiting = waitingSince == null ? null : Math.max(0, Duration.between(waitingSince, snapshot).getSeconds());
        UUID execution = rs.getObject("execution_id", UUID.class);
        return new Lot(rs.getObject("id", UUID.class), rs.getObject("visit_id", UUID.class), rs.getString("lot_number"),
                rs.getObject("style_id", UUID.class), rs.getString("style_number"), rs.getBigDecimal("quantity"), rs.getString("quantity_unit"),
                rs.getString("status"), queue, workStatus, rs.getString("station_outcome"),
                new Location(locationType, rs.getObject("current_location_id", UUID.class), rs.getString("location_code"), rs.getString("location_name")),
                execution == null ? null : new StationDisplay.Process(execution, rs.getObject("process_id", UUID.class),
                        rs.getString("process_code"), rs.getString("process_name"), processStatus),
                machines(rs.getString("machines")), station(rs, "previous"), station(rs, "next"),
                new Timing(planned, elapsed, nullableLong(rs, "delay_seconds"), percent, waiting), null);
    }

    private Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private OffsetDateTime later(OffsetDateTime first, OffsetDateTime second) {
        if (first == null) return second;
        return second == null || first.isAfter(second) ? first : second;
    }

    private List<Machine> machines(String payload) {
        try {
            return json.readValue(payload, new TypeReference<List<Machine>>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid machine projection", e);
        }
    }

    private Station station(ResultSet rs, String prefix) throws SQLException {
        UUID id = rs.getObject(prefix + "_station_id", UUID.class);
        return id == null ? null : new Station(id, rs.getString(prefix + "_station_code"), rs.getString(prefix + "_station_name"));
    }
}
