package com.yesbee.nwtrack.auth;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class StyleConfiguratorStationAccessTest {
    @Test void styleConfiguratorCanLoadAtActiveStationZeroWithoutStoredAssignment(){
        JdbcTemplate jdbc=mock(JdbcTemplate.class);AccessPolicy policy=spy(new AccessPolicy(jdbc));
        UUID user=UUID.randomUUID(),zero=UUID.randomUUID();
        doReturn(false).when(policy).global(user);doReturn("STYLE_CONFIGURATOR").when(policy).role(user);
        when(jdbc.queryForObject("select count(*) from stations where id=? and is_station_zero and active",Integer.class,zero)).thenReturn(1);
        assertThatCode(()->policy.station(user,zero,true)).doesNotThrowAnyException();
        verify(jdbc).queryForObject("select count(*) from stations where id=? and is_station_zero and active",Integer.class,zero);
        verifyNoMoreInteractions(jdbc);
    }
    @Test void automaticAccessDoesNotExtendToOtherOrInactiveStations(){
        JdbcTemplate jdbc=mock(JdbcTemplate.class);AccessPolicy policy=spy(new AccessPolicy(jdbc));
        UUID user=UUID.randomUUID(),other=UUID.randomUUID();
        doReturn(false).when(policy).global(user);doReturn("STYLE_CONFIGURATOR").when(policy).role(user);
        when(jdbc.queryForObject("select count(*) from stations where id=? and is_station_zero and active",Integer.class,other)).thenReturn(0);
        assertThatThrownBy(()->policy.station(user,other,true)).isInstanceOf(AccessDeniedException.class);
    }
    @Test void processManagerStillNeedsAnAssignment(){
        JdbcTemplate jdbc=mock(JdbcTemplate.class);AccessPolicy policy=spy(new AccessPolicy(jdbc));
        UUID user=UUID.randomUUID(),zero=UUID.randomUUID();
        doReturn(false).when(policy).global(user);doReturn("PROCESS_MANAGER").when(policy).role(user);
        assertThatThrownBy(()->policy.station(user,zero,true)).isInstanceOf(AccessDeniedException.class);
    }
}
