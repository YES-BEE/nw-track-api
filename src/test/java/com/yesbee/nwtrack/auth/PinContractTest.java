package com.yesbee.nwtrack.auth;

import org.junit.jupiter.api.Test;
import jakarta.validation.ConstraintValidatorContext;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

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

    @Test void givenFactoryModeWhenValidatingLoginAndCurrentCredentialsThenTheSelectedRulesAreRequired() {
        var context=mock(ConstraintValidatorContext.class);
        when(context.buildConstraintViolationWithTemplate(anyString()))
                .thenReturn(mock(ConstraintValidatorContext.ConstraintViolationBuilder.class));
        var pin=new CredentialInputValidator(policy(CredentialPolicyProperties.Mode.PIN));
        var password=new CredentialInputValidator(policy(CredentialPolicyProperties.Mode.PASSWORD));
        assertThat(pin.isValid("0123",context)).isTrue();
        assertThat(pin.isValid(" an existing password ",context)).isFalse();
        assertThat(password.isValid("0123",context)).isFalse();
        assertThat(password.isValid(" exact password ",context)).isTrue();
        assertThat(password.isValid("x".repeat(129),context)).isFalse();
    }

    @Test void givenFactoryModeWhenPublishingRulesThenExistingAndNewCredentialRulesMatch() {
        for(var mode:CredentialPolicyProperties.Mode.values()) {
            var view=policy(mode).view();
            assertThat(view.existingCredential().minLength()).isEqualTo(view.minLength());
            assertThat(view.existingCredential().maxLength()).isEqualTo(view.maxLength());
            assertThat(view.existingCredential().digitsOnly()).isEqualTo(view.digitsOnly());
        }
    }
}
