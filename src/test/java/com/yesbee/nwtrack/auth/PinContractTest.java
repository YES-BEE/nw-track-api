package com.yesbee.nwtrack.auth;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class PinContractTest {
    private CredentialPolicyService policy(CredentialPolicyProperties.Mode mode) {
        return new CredentialPolicyService(new CredentialPolicyProperties(mode,12,128),mock(JdbcTemplate.class));
    }

    @Test void givenDefaultPinRulesWhenValidatingNewCredentialsThenOnlyFourAsciiDigitsAreAccepted() {
        var policy=policy(CredentialPolicyProperties.Mode.PIN);
        for(String invalid:List.of("123","12345","abcd"," 1234","1234 ","\uFF11\uFF12\uFF13\uFF14","12\n3"))
            assertThat(policy.validationError(invalid)).isNotNull();
        assertThat(policy.validationError(null)).isNotNull();
        assertThat(policy.validationError("0123")).isNull();
        assertThat(policy.view().digitsOnly()).isTrue();
    }

    @Test void givenPasswordRulesWhenValidatingTextThenWhitespaceAndUnicodeAreCountedWithoutNormalization() {
        var policy=policy(CredentialPolicyProperties.Mode.PASSWORD);
        assertThat(policy.validationError("0123")).isNotNull();
        assertThat(policy.validationError(" exact secret ")).isNull();
        assertThat(policy.validationError("x".repeat(128))).isNull();
        assertThat(policy.validationError("x".repeat(129))).isNotNull();
        assertThat(policy.validationError("\uD83D\uDD12".repeat(12))).isNull();
        assertThat(policy.validationError(" ".repeat(20))).isNotNull();
        assertThat(policy.view().digitsOnly()).isFalse();
    }

    @Test void givenExistingSecretsWhenAuthenticatingDuringTransitionsThenEnrollmentRulesAreNotApplied() {
        assertThat(CredentialPolicyService.validInput("0123")).isTrue();
        assertThat(CredentialPolicyService.validInput(" an existing password ")).isTrue();
        assertThat(CredentialPolicyService.validInput("x".repeat(1025))).isFalse();
        assertThat(CredentialPolicyService.validInput(null)).isFalse();
    }

    @Test void givenPolicyChangesWhenComparingVersionsThenStaleCredentialsAndSessionsRequireUpgrade() {
        var pin=policy(CredentialPolicyProperties.Mode.PIN);
        var password=policy(CredentialPolicyProperties.Mode.PASSWORD);
        assertThat(pin.needsUpgrade(CredentialPolicyService.PIN_VERSION)).isFalse();
        assertThat(password.needsUpgrade(CredentialPolicyService.PIN_VERSION)).isTrue();
        assertThat(pin.needsUpgrade(password.version())).isTrue();
        assertThat(pin.acceptsTokenPolicy(null)).isTrue();
        assertThat(password.acceptsTokenPolicy(null)).isFalse();
        assertThat(password.acceptsTokenPolicy(pin.version())).isFalse();
        var stricter=new CredentialPolicyService(new CredentialPolicyProperties(CredentialPolicyProperties.Mode.PASSWORD,16,128),mock(JdbcTemplate.class));
        assertThat(stricter.needsUpgrade(password.version())).isTrue();
        assertThat(stricter.acceptsTokenPolicy(password.version())).isFalse();
    }
}
