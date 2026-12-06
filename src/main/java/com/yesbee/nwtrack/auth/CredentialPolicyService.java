package com.yesbee.nwtrack.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Active rules govern new credentials; old secrets are verified unchanged. */
@Service
public class CredentialPolicyService {
    public static final int INPUT_MAX_LENGTH = 1024;
    public static final String PIN_VERSION = "PIN:4:4:ASCII:v1";
    private final CredentialPolicyProperties properties;
    private final JdbcTemplate jdbc;

    public CredentialPolicyService(CredentialPolicyProperties properties, JdbcTemplate jdbc) {
        this.properties = properties;
        this.jdbc = jdbc;
    }

    public record ExistingCredentialRules(int minLength, int maxLength, boolean digitsOnly) {}
    @Schema(name = "CredentialPolicy")
    public record View(CredentialPolicyProperties.Mode mode, int minLength, int maxLength,
                       boolean digitsOnly, String policyVersion, String lengthUnit,
                       boolean blankAllowed, boolean preserveWhitespace,
                       ExistingCredentialRules existingCredential) {}

    public View view() {
        boolean pin = properties.credentialMode() == CredentialPolicyProperties.Mode.PIN;
        return new View(properties.credentialMode(), pin ? 4 : properties.passwordMinLength(),
                pin ? 4 : properties.passwordMaxLength(), pin, version(), "UNICODE_CODE_POINTS", false, true,
                new ExistingCredentialRules(1, INPUT_MAX_LENGTH, false));
    }

    public String version() {
        return properties.credentialMode() == CredentialPolicyProperties.Mode.PIN ? PIN_VERSION
                : "PASSWORD:" + properties.passwordMinLength() + ":" + properties.passwordMaxLength() + ":CODE_POINTS:v1";
    }

    public static boolean validInput(String value) {
        return value != null && !value.isBlank()
                && value.codePointCount(0, value.length()) <= INPUT_MAX_LENGTH;
    }

    public String validationError(String value) {
        if (!validInput(value)) return "Enter a nonblank credential of at most 1024 characters.";
        if (properties.credentialMode() == CredentialPolicyProperties.Mode.PIN) {
            return value.matches("[0-9]{4}") ? null : "Enter exactly four numeric digits.";
        }
        int length = value.codePointCount(0, value.length());
        return length >= properties.passwordMinLength() && length <= properties.passwordMaxLength() ? null
                : "Password must contain between " + properties.passwordMinLength() + " and "
                    + properties.passwordMaxLength() + " characters.";
    }

    public void requireNewCredential(String value) {
        String error = validationError(value);
        if (error != null) throw new IllegalArgumentException(error);
    }

    public boolean needsUpgrade(String storedVersion) {
        return !version().equals(storedVersion);
    }

    public boolean requiresChange(UUID user) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select must_change_password or credential_policy_version<>? from users where id=?",
                Boolean.class, version(), user));
    }

    public boolean acceptsTokenPolicy(String tokenVersion) {
        // V21 PIN clients may retain their original tokens during the default-mode upgrade.
        return version().equals(tokenVersion) || (tokenVersion == null && PIN_VERSION.equals(version()));
    }
}
