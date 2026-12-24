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
    public CredentialTokenValidator(JdbcTemplate jdbc) { this.jdbc=jdbc; }

    @Override public OAuth2TokenValidatorResult validate(Jwt token) {
        Object version = token.getClaims().get("credentialVersion");
        String account = token.getClaimAsString("accountId");
        if (version instanceof Number number && account != null && token.getSubject() != null) {
            try {
                UUID id=UUID.fromString(account);
                Integer disabled=jdbc.queryForObject("select count(*) from users where id=? and lower(username)=lower(?) and not enabled",Integer.class,id,token.getSubject());
                if(disabled!=null&&disabled>0)return OAuth2TokenValidatorResult.failure(new OAuth2Error("ACCOUNT_DEACTIVATED","Your account has been deactivated",null));
                Integer matches = jdbc.queryForObject("select count(*) from users where id=? and lower(username)=lower(?) and enabled and credential_version=?",
                        Integer.class,id,token.getSubject(),number.longValue());
                if (matches != null && matches == 1) {
                    Object roleVersion=token.getClaim("roleVersion");
                    if(roleVersion!=null&&!(roleVersion instanceof Number))return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token","Invalid session version",null));
                    long issued=roleVersion==null?0:((Number)roleVersion).longValue();
                    Integer current=jdbc.queryForObject("select count(*) from user_roles ur join roles r on r.id=ur.role_id where ur.user_id=? and r.active and r.access_version=?",Integer.class,id,issued);
                    if(current!=null&&current==1)return OAuth2TokenValidatorResult.success();
                    return OAuth2TokenValidatorResult.failure(new OAuth2Error("ACCESS_CHANGED",AccessChangedException.MESSAGE,null));
                }
            } catch (IllegalArgumentException ignored) {
                // Invalid account identifiers cannot represent an authenticated session.
            }
        }
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token","Session is no longer valid; sign in again.",null));
    }
}
