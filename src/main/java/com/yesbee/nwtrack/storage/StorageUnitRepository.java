package com.yesbee.nwtrack.storage;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.yesbee.nwtrack.shared.ApiPage;
import com.yesbee.nwtrack.shared.Pages;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Map;
import java.util.UUID;

@Repository
public class StorageUnitRepository {
    private static final String SELECT = """
            select sl.id,sl.code,sl.name,sl.active,sl.version,
                   n.id tag_id,n.uid nfc_uid,n.name tag_name,
                   exists(select 1 from storage_occupancies so
                          where so.storage_location_id=sl.id and so.retrieved_at is null) occupied
            from storage_locations sl
            left join nfc_tags n on n.storage_location_id=sl.id and n.active
            """;
    private final JdbcTemplate jdbc;

    public StorageUnitRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public ApiPage<StorageUnitView> list() {
        return Pages.query(jdbc, SELECT + " order by sl.code").map(StorageUnitRepository::view);
    }

    public StorageUnitView get(UUID id) {
        return view(jdbc.queryForMap(SELECT + " where sl.id=?", id));
    }

    public ApiPage<Map<String, Object>> occupancies(UUID id, String lotPredicate) {
        get(id);
        return Pages.query(jdbc, """
                select so.id,so.lot_id,l.lot_number,so.stored_at,so.stored_by
                from storage_occupancies so join lots l on l.id=so.lot_id
                where so.storage_location_id=? and so.retrieved_at is null and
                """ + lotPredicate + " order by so.stored_at", id);
    }

    private static StorageUnitView view(Map<String, Object> row) {
        return new StorageUnitView((UUID) row.get("id"), (String) row.get("code"),
                (String) row.get("name"), (boolean) row.get("active"),
                ((Number) row.get("version")).longValue(), (UUID) row.get("tag_id"),
                (String) row.get("nfc_uid"), (String) row.get("tag_name"), (boolean) row.get("occupied"));
    }

    public record StorageUnitView(UUID id, String code, String name, boolean active, long version,
                                  @JsonProperty("tag_id") UUID tagId,
                                  @JsonProperty("nfc_uid") String nfcUid,
                                  @JsonProperty("tag_name") String tagName,
                                  boolean occupied) {}
}
