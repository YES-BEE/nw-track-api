package com.yesbee.nwtrack.storage;

import com.yesbee.nwtrack.masterdata.ConfigurationService;
import com.yesbee.nwtrack.masterdata.NfcAssetService;
import com.yesbee.nwtrack.shared.BusinessRuleException;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

import java.util.Locale;
import java.util.UUID;

@Service
public class StorageUnitService {
    private final JdbcTemplate jdbc;
    private final ConfigurationService configurations;
    private final NfcAssetService nfc;

    public StorageUnitService(JdbcTemplate jdbc, ConfigurationService configurations, NfcAssetService nfc) {
        this.jdbc = jdbc;
        this.configurations = configurations;
        this.nfc = nfc;
    }

    @Transactional
    public UUID save(UUID existing, UnitCommand command, UUID actor) {
        UUID id = existing == null ? UUID.randomUUID() : existing;
        String code = command.code().trim().toUpperCase(Locale.ROOT);
        if (existing != null) lock(id);
        jdbc.queryForList("select pg_advisory_xact_lock(hashtextextended(?::text,19))", code);
        if (jdbc.queryForObject("select count(*) from storage_locations where upper(btrim(code))=? and id<>?",
                Integer.class, code, id) > 0) {
            throw new BusinessRuleException("STORAGE_NUMBER_EXISTS", "Storage Unit number already exists");
        }
        UUID currentTag = existing == null ? null : jdbc.queryForObject(
                "select (select id from nfc_tags where storage_location_id=? and active)", UUID.class, id);
        String uid = command.tagId() == null && (command.nfcUid() == null || command.nfcUid().isBlank())
                && currentTag != null ? configurations.registeredUid(null, currentTag)
                : configurations.registeredUid(command.nfcUid(), command.tagId());
        UUID selectedTag = jdbc.queryForObject("select id from nfc_tags where uid=? and status='ACTIVE'", UUID.class, uid);
        boolean replacing = currentTag != null && !currentTag.equals(selectedTag);
        if (replacing) assertEmpty(id);
        if (existing == null) {
            jdbc.update("insert into storage_locations(id,code,name) values (?,?,?)", id, code, command.name().trim());
        } else {
            jdbc.update("update storage_locations set code=?,name=?,version=version+1 where id=?", code, command.name().trim(), id);
        }
        if (!selectedTag.equals(currentTag)) {
            if (replacing) nfc.replaceStorageTag(id, currentTag, selectedTag, actor);
            else configurations.assignRegistered(uid, "STORAGE_UNIT", id, actor);
        }
        return id;
    }

    @Transactional
    public void status(UUID id, boolean active) {
        lock(id);
        if (!active) assertEmpty(id);
        else assertTagged(id);
        jdbc.update("update storage_locations set active=?,version=version+1 where id=?", active, id);
    }

    /** Caller must keep this lock until the placement transaction commits. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void assertAvailable(UUID id) {
        if (!lock(id)) throw new BusinessRuleException("STORAGE_UNIT_INACTIVE", "Storage Unit is inactive");
        assertTagged(id);
        assertEmpty(id);
    }

    private boolean lock(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select active from storage_locations where id=? for update", Boolean.class, id));
    }

    private void assertTagged(UUID id) {
        if (jdbc.queryForObject("select count(*) from nfc_tags where storage_location_id=? and active and status='ACTIVE'",
                Integer.class, id) != 1) {
            throw new BusinessRuleException("STORAGE_TAG_REQUIRED", "Storage Unit requires exactly one active NFC tag");
        }
    }

    private void assertEmpty(UUID id) {
        if (jdbc.queryForObject("select count(*) from storage_occupancies where storage_location_id=? and retrieved_at is null",
                Integer.class, id) > 0) {
            throw new BusinessRuleException("STORAGE_UNIT_OCCUPIED", "Storage Unit is occupied. Retrieve its lot first");
        }
    }

    public record UnitCommand(@NotBlank @Size(max = 80) String code,
                              @NotBlank @Size(max = 150) String name,
                              UUID tagId, @Size(max = 128) String nfcUid) {}
}
