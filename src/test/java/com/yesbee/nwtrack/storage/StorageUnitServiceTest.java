package com.yesbee.nwtrack.storage;

import com.yesbee.nwtrack.masterdata.ConfigurationService;
import com.yesbee.nwtrack.masterdata.NfcAssetService;
import com.yesbee.nwtrack.shared.BusinessRuleException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StorageUnitServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ConfigurationService configurations = mock(ConfigurationService.class);
    private final NfcAssetService nfc = mock(NfcAssetService.class);
    private final UUID unit = UUID.randomUUID();
    private StorageUnitService service;

    @BeforeEach
    void givenStorageService() {
        service = new StorageUnitService(jdbc, configurations, nfc);
    }

    @Test
    void givenOccupiedUnit_whenPlacingAnotherLot_thenRejectWithoutWriting() {
        when(jdbc.queryForObject(contains("select active"), eq(Boolean.class), eq(unit))).thenReturn(true);
        when(jdbc.queryForObject(contains("nfc_tags"), eq(Integer.class), eq(unit))).thenReturn(1);
        when(jdbc.queryForObject(contains("storage_occupancies"), eq(Integer.class), eq(unit))).thenReturn(1);

        assertThatThrownBy(() -> service.assertAvailable(unit))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessageContaining("occupied");
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void givenInactiveUnit_whenPlacingLot_thenReject() {
        when(jdbc.queryForObject(contains("select active"), eq(Boolean.class), eq(unit))).thenReturn(false);
        assertThatThrownBy(() -> service.assertAvailable(unit))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessageContaining("inactive");
    }

    @Test
    void givenOccupiedUnit_whenDeactivating_thenReject() {
        when(jdbc.queryForObject(contains("select active"), eq(Boolean.class), eq(unit))).thenReturn(true);
        when(jdbc.queryForObject(contains("storage_occupancies"), eq(Integer.class), eq(unit))).thenReturn(1);
        assertThatThrownBy(() -> service.status(unit, false))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessageContaining("occupied");
    }
}
