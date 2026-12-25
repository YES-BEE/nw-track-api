package com.yesbee.nwtrack.auth;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TrolleyTagAccessTest {
    AccessPolicy portal(boolean preparation, boolean tags, boolean trolleys) {
        AccessPolicy policy=spy(new AccessPolicy(mock(JdbcTemplate.class)));
        doReturn(false).when(policy).padTagManager();
        doReturn(preparation).when(policy).pcStyleConfigurator();
        doReturn(tags).when(policy).hasModule("tags");
        doReturn(trolleys).when(policy).hasModule("trolleys");
        doReturn(false).when(policy).global();
        return policy;
    }
    @Test void portalPreparationRequiresBothTagAndTrolleyModules() {
        assertThatCode(()->portal(true,true,true).asset("TROLLEY",UUID.randomUUID())).doesNotThrowAnyException();
        for(boolean[] grants:new boolean[][]{{true,false,true},{true,true,false},{false,true,true}}) {
            assertThatThrownBy(()->portal(grants[0],grants[1],grants[2]).asset("TROLLEY",UUID.randomUUID()))
                .isInstanceOf(AccessDeniedException.class);
        }
    }
    @Test void existingPadTagAccessStillWorks() {
        AccessPolicy policy=portal(false,false,false);
        doReturn(true).when(policy).padTagManager();
        assertThatCode(()->policy.asset("TROLLEY",UUID.randomUUID())).doesNotThrowAnyException();
    }
}
