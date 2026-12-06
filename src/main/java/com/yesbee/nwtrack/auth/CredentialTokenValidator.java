package com.yesbee.nwtrack.auth;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import java.util.UUID;

/** Credential reset invalidates every previously issued bearer token immediately. */
@Component
public class CredentialTokenValidator implements OAuth2TokenValidator<Jwt> {
    private final JdbcTemplate jdbc;
    private final CredentialPolicyService policy;
    public CredentialTokenValidator(JdbcTemplate jdbc, CredentialPolicyService policy) { this.jdbc=jdbc; this.policy=policy; }

    @Override public OAuth2TokenValidatorResult validate(Jwt token) {
        Object version = token.getClaims().get("credentialVersion");
        String account = token.getClaimAsString("accountId");
        if (version instanceof Number number && account != null && token.getSubject() != null
                && policy.acceptsTokenPolicy(token.getClaimAsString("credentialPolicyVersion"))) {
            try {
                UUID id=UUID.fromString(account);
                Integer matches = jdbc.queryForObject("select count(*) from users where id=? and lower(username)=lower(?) and enabled and credential_version=?",
                        Integer.class,id,token.getSubject(),number.longValue());
                if (matches != null && matches == 1) return OAuth2TokenValidatorResult.success();
            } catch (IllegalArgumentException ignored) {
                // Invalid account identifiers cannot represent an authenticated session.
            }
        }
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token","Session is no longer valid; sign in again.",null));
    }
}
