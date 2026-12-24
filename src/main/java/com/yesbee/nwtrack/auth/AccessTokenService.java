package com.yesbee.nwtrack.auth;

import com.yesbee.nwtrack.config.NwTrackProperties;
import com.yesbee.nwtrack.users.ProcessAssignmentService;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;

@Service
public class AccessTokenService {
    private final JdbcTemplate jdbc;
    private final JwtEncoder encoder;
    private final NwTrackProperties properties;
    private final AccessPolicy access;
    private final ProcessAssignmentService assignments;

    public AccessTokenService(JdbcTemplate jdbc, JwtEncoder encoder, NwTrackProperties properties,
            AccessPolicy access, ProcessAssignmentService assignments) {
        this.jdbc=jdbc; this.encoder=encoder; this.properties=properties; this.access=access; this.assignments=assignments;
    }

    // Call inside the credential operation's transaction, before checking its hash.
    public UUID lockAccount(String username) {
        var ids = jdbc.queryForList("select id from users where lower(username)=lower(?) and enabled for update", UUID.class, username.trim());
        if (ids.isEmpty()) throw new BadCredentialsException("Invalid username or credential");
        return ids.getFirst();
    }

    public AuthController.TokenResponse issue(UUID userId, String clientType) {
        return issue(userId,clientType,null);
    }
    public AuthController.TokenResponse issue(UUID userId, String clientType, Long expectedRoleVersion) {
        var row = jdbc.queryForMap("select username,credential_version from users where id=? and enabled for update", userId);
        String username = (String) row.get("username");
        access.channel(username, clientType);
        var roles = jdbc.queryForList("select r.code from roles r join user_roles ur on ur.role_id=r.id where ur.user_id=?", String.class, userId);
        Long roleVersion=jdbc.queryForObject("select r.access_version from roles r join user_roles ur on ur.role_id=r.id where ur.user_id=?",Long.class,userId);
        if(expectedRoleVersion!=null&&!expectedRoleVersion.equals(roleVersion))throw new AccessChangedException();
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer(properties.security().issuer()).issuedAt(now)
                .expiresAt(now.plus(properties.security().accessTokenTtl())).subject(username)
                .claim("accountId",userId.toString()).claim("credentialVersion",((Number)row.get("credential_version")).longValue())
                .claim("roles",roles).claim("clientType",clientType).claim("roleVersion",roleVersion).build();
        String token = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),claims)).getTokenValue();
        return new AuthController.TokenResponse(token,"Bearer",properties.security().accessTokenTtl().toSeconds(),
                username,roles,assignments.list(userId),access.modulesForUsername(username),access.padWorkflow(userId));
    }

    public UUID lockCurrent(Jwt token) {
        UUID id = lockAccount(token.getSubject());
        Number version = token.getClaim("credentialVersion");
        Long current = jdbc.queryForObject("select credential_version from users where id=?", Long.class, id);
        if (version == null || current == null || version.longValue() != current || !id.toString().equals(token.getClaimAsString("accountId"))) {
            throw new BadCredentialsException("Session is no longer valid; sign in again.");
        }
        return id;
    }
}
