package com.yesbee.nwtrack.auth;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import static org.assertj.core.api.Assertions.assertThat;

class CredentialPolicyPropertiesTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner().withUserConfiguration(Config.class);

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(CredentialPolicyProperties.class)
    static class Config {}

    @Test void givenNoOverridesWhenBindingThenPinAndPasswordDefaultsAreAvailable() {
        context.run(app -> {
            assertThat(app).hasNotFailed();
            var rules = app.getBean(CredentialPolicyProperties.class);
            assertThat(rules.credentialMode()).isEqualTo(CredentialPolicyProperties.Mode.PIN);
            assertThat(rules.passwordMinLength()).isEqualTo(12);
            assertThat(rules.passwordMaxLength()).isEqualTo(128);
        });
    }

    @Test void givenInvalidConfigurationWhenStartingThenItIsRejected() {
        for (String[] invalid : new String[][] {
                {"nwtrack.auth.credential-mode=UNKNOWN"},
                {"nwtrack.auth.password-min-length=0"},
                {"nwtrack.auth.password-min-length=20", "nwtrack.auth.password-max-length=12"},
                {"nwtrack.auth.password-max-length=1025"}}) {
            context.withPropertyValues(invalid).run(app -> assertThat(app).hasFailed());
        }
    }

    @Test void givenPasswordOverridesWhenBindingThenTheConfiguredBoundsAreUsed() {
        context.withPropertyValues("nwtrack.auth.credential-mode=PASSWORD", "nwtrack.auth.password-min-length=16",
                "nwtrack.auth.password-max-length=80").run(app -> {
            assertThat(app).hasNotFailed();
            var rules=app.getBean(CredentialPolicyProperties.class);
            assertThat(rules.credentialMode()).isEqualTo(CredentialPolicyProperties.Mode.PASSWORD);
            assertThat(rules.passwordMinLength()).isEqualTo(16);
            assertThat(rules.passwordMaxLength()).isEqualTo(80);
        });
    }
}
