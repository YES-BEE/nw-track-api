package com.yesbee.nwtrack.auth;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("nwtrack.auth")
public record CredentialPolicyProperties(
        @NotNull @DefaultValue("PIN") Mode credentialMode,
        @Min(1) @Max(1024) @DefaultValue("12") int passwordMinLength,
        @Min(1) @Max(1024) @DefaultValue("128") int passwordMaxLength) {
    public enum Mode { PIN, PASSWORD }

    @AssertTrue(message = "Password minimum length must not exceed maximum length")
    public boolean isPasswordRangeValid() {
        return passwordMinLength <= passwordMaxLength;
    }
}
