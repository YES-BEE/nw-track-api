package com.yesbee.nwtrack.auth;

import com.yesbee.nwtrack.config.NwTrackProperties;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class BootstrapCredentialPolicyTest {
    private static final String COUNT="select count(*) from user_roles ur join roles r on r.id=ur.role_id where r.code='NW'";
    private NwTrackProperties properties() {
        return new NwTrackProperties("Factory",new NwTrackProperties.Security("secret","issuer",Duration.ofMinutes(15),"admin","0123"),
                new NwTrackProperties.Transport("simulator",Duration.ofSeconds(1)));
    }

    @Test void givenAnExistingAdministratorWhenSwitchingToPasswordThenTheUnusedBootstrapPinDoesNotBlockStartup() {
        var jdbc=mock(JdbcTemplate.class);
        var encoder=mock(PasswordEncoder.class);
        when(jdbc.queryForObject(COUNT,Integer.class)).thenReturn(1);
        var policy=new CredentialPolicyService(new CredentialPolicyProperties(CredentialPolicyProperties.Mode.PASSWORD,12,128),jdbc);
        new BootstrapAdminInitializer(jdbc,encoder,properties(),policy).run(null);
        verifyNoInteractions(encoder);
    }

    @Test void givenAFreshDatabaseWhenBootstrapCredentialDoesNotMeetPasswordRulesThenStartupRejectsIt() {
        var jdbc=mock(JdbcTemplate.class);
        var encoder=mock(PasswordEncoder.class);
        when(jdbc.queryForObject(COUNT,Integer.class)).thenReturn(0);
        var policy=new CredentialPolicyService(new CredentialPolicyProperties(CredentialPolicyProperties.Mode.PASSWORD,12,128),jdbc);
        assertThatThrownBy(()->new BootstrapAdminInitializer(jdbc,encoder,properties(),policy).run(null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("between 12 and 128");
        verifyNoInteractions(encoder);
    }
}
