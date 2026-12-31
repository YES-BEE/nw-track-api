package com.yesbee.nwtrack.production;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yesbee.nwtrack.auth.AccessPolicy;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LotLifecyclePermissionsTest {
    @ParameterizedTest
    @CsvSource({
        "PRODUCTION_MANAGER,PC,false,false,false,true,true,true",
        "NW,PC,false,false,false,true,true,true",
        "ADMIN_IT,PC,false,false,false,true,true,true",
        "TOP_MANAGER,PC,false,false,false,false,false,false",
        "STYLE_CONFIGURATOR,PC,true,true,false,true,false,true",
        "STYLE_CONFIGURATOR,PC,true,false,false,true,false,false",
        "STYLE_CONFIGURATOR,PC,false,true,false,false,false,false",
        "PROCESS_MANAGER,PC,false,false,true,false,false,true",
        "PROCESS_MANAGER,PC,false,false,false,false,false,false",
        "PROCESS_MANAGER,PC,false,true,true,false,false,false",
        "CUSTOM_PREPARATION,PC,true,true,true,false,false,false",
        "PRODUCTION_MANAGER,PAD,false,false,true,false,false,false",
        "STYLE_CONFIGURATOR,PAD,true,true,false,false,false,false"
    })
    void administrationRequiresTheRightRoleOwnershipStationAndChannel(String role,String channel,boolean owner,boolean zero,boolean assigned,boolean cancel,boolean resume,boolean removal){
        JdbcTemplate jdbc=mock(JdbcTemplate.class);AccessPolicy access=mock(AccessPolicy.class);
        UUID actor=UUID.randomUUID(),lot=UUID.randomUUID();
        when(access.role()).thenReturn(role);when(access.actor()).thenReturn(actor);when(access.clientType()).thenReturn(channel);
        when(jdbc.queryForObject(contains("s.created_by"),eq(Boolean.class),eq(lot),eq(actor))).thenReturn(owner);
        when(jdbc.queryForObject(contains("coalesce(c.previous_status"),eq(Boolean.class),eq(lot))).thenReturn(zero);
        when(jdbc.queryForObject(contains("effective_user_process_assignments"),eq(Boolean.class),eq(lot),eq(actor))).thenReturn(assigned);
        var permissions=new LotLifecycleService(jdbc,access,new ObjectMapper()).permissions(lot);
        assertThat(permissions).containsEntry("cancel",cancel).containsEntry("resume",resume).containsEntry("confirmRemoval",removal);
    }
}
