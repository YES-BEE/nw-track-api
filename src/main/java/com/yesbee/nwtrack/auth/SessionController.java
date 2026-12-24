package com.yesbee.nwtrack.auth;

import com.yesbee.nwtrack.shared.ActorResolver;
import com.yesbee.nwtrack.shared.ApiPage;
import com.yesbee.nwtrack.shared.Pages;
import com.yesbee.nwtrack.users.ProcessAssignmentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.Valid;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.authentication.DisabledException;

@RestController @RequestMapping("/api/v1/auth") @Tag(name="Authentication sessions")
public class SessionController {
    private final JdbcTemplate jdbc;private final ActorResolver actors;private final PasswordEncoder passwords;private final AccessTokenService tokens;private final AccessPolicy access;private final ProcessAssignmentService assignments;private final CredentialPolicyService policy;
    public SessionController(JdbcTemplate jdbc,ActorResolver actors,PasswordEncoder passwords,AccessTokenService tokens,AccessPolicy access,ProcessAssignmentService assignments,CredentialPolicyService policy){this.jdbc=jdbc;this.actors=actors;this.passwords=passwords;this.tokens=tokens;this.access=access;this.assignments=assignments;this.policy=policy;}
    @GetMapping("/me") public Map<String,Object> me(@AuthenticationPrincipal Jwt jwt){
        UUID id=actors.id(jwt);
        Map<String,Object> result=new LinkedHashMap<>(jdbc.queryForMap("select id,username,display_name,enabled,must_change_password,initial_password_expires_at from users where id=?",id));
        result.put("status",Boolean.TRUE.equals(result.get("enabled"))?"ACTIVE":"INACTIVE");
        result.put("padWorkflow",access.padWorkflow(id));result.put("role",access.role(id));result.put("clientType",jwt.getClaimAsString("clientType"));
        result.put("permissions",access.effectivePermissions(id,Objects.requireNonNullElse(jwt.getClaimAsString("clientType"),"PC")));
        result.put("processAssignments",assignments.list(id));
        result.put("stationAssignments",assignments.stations(id));
        result.put("modules",access.modulesForUsername(jwt.getSubject()));
        return result;
    }
    @PostMapping("/change-password") @Transactional
    @Operation(summary = "Change credential", description = "Verifies the exact current credential, invalidates previous sessions and returns replacement authentication. Adopt authentication.accessToken before issuing a new refresh token and reloading the profile.")
    public PasswordChangeResponse password(@AuthenticationPrincipal Jwt jwt,@Valid @RequestBody PasswordChange r) {
        UUID id=tokens.lockCurrent(jwt);
        String current=jdbc.queryForObject("select password_hash from users where id=?",String.class,id);
        if(!passwords.matches(r.currentPassword(),current))throw new BadCredentialsException("Current credential is incorrect");
        if(passwords.matches(r.newPassword(),current))throw new IllegalArgumentException("New credential must differ from the current credential");
        jdbc.update("update users set password_hash=?,must_change_password=false,initial_password_expires_at=null,credential_version=credential_version+1,updated_at=now() where id=?",passwords.encode(r.newPassword()),id);
        jdbc.update("update refresh_tokens set revoked_at=now() where user_id=? and revoked_at is null",id);
        return new PasswordChangeResponse(true,tokens.issue(id,jwt.getClaimAsString("clientType")));
    }
    @PostMapping("/refresh-tokens") @Transactional
    public RefreshResponse createRefresh(@AuthenticationPrincipal Jwt jwt) {
        UUID userId=tokens.lockCurrent(jwt);
        if(policy.requiresChange(userId))
            throw new AccessDeniedException("Change your initial or reset credential first");
        String raw=randomToken(); UUID id=UUID.randomUUID();
        OffsetDateTime expires=jdbc.queryForObject("insert into refresh_tokens(id,user_id,token_hash,expires_at,client_type,role_access_version) values (?,?,?,now()+interval '7 days',?,?) returning expires_at",OffsetDateTime.class,id,userId,hash(raw),jwt.getClaimAsString("clientType"),jwt.getClaim("roleVersion")==null?0:((Number)jwt.getClaim("roleVersion")).longValue());
        return new RefreshResponse(raw,expires);
    }
    @PostMapping("/refresh") @Transactional
    public AuthController.TokenResponse refresh(@Valid @RequestBody RefreshRequest r) {
        var disabled=jdbc.queryForObject("select count(*) from refresh_tokens rt join users u on u.id=rt.user_id where rt.token_hash=? and rt.expires_at>now() and not u.enabled",Integer.class,hash(r.refreshToken()));
        if(disabled!=null&&disabled>0)throw new DisabledException("Your account has been deactivated");
        if(jdbc.queryForObject("select count(*) from refresh_tokens rt join user_roles ur on ur.user_id=rt.user_id join roles r on r.id=ur.role_id where rt.token_hash=? and rt.expires_at>now() and rt.role_access_version<>r.access_version",Integer.class,hash(r.refreshToken()))>0)throw new AccessChangedException();
        var sessions=jdbc.query("select rt.id,u.id,u.username,rt.client_type,rt.role_access_version from refresh_tokens rt join users u on u.id=rt.user_id where rt.token_hash=? and rt.revoked_at is null and rt.expires_at>now() and u.enabled",(rs,n)->new SessionRow((UUID)rs.getObject(1),(UUID)rs.getObject(2),rs.getString(3),rs.getString(4),rs.getLong(5)),hash(r.refreshToken()));
        if(sessions.isEmpty())throw new BadCredentialsException("Refresh token is invalid or expired");
        var session=sessions.getFirst();
        tokens.lockAccount(session.username());
        if(jdbc.queryForObject("select count(*) from refresh_tokens rt join users u on u.id=rt.user_id where rt.id=? and rt.revoked_at is null and rt.expires_at>now() and u.enabled and not u.must_change_password",Integer.class,session.id())!=1 || policy.requiresChange(session.userId()))
            throw new BadCredentialsException("Refresh token is invalid or expired");
        return tokens.issue(session.userId(),session.clientType(),session.roleVersion());
    }
    @GetMapping("/sessions") public ApiPage<Map<String,Object>> sessions(@AuthenticationPrincipal Jwt jwt){return Pages.query(jdbc,"select id,created_at,expires_at,revoked_at from refresh_tokens where user_id=? order by created_at desc,id",actors.id(jwt));}
    @DeleteMapping("/sessions/{id}") public void revoke(@PathVariable UUID id,@AuthenticationPrincipal Jwt jwt){jdbc.update("update refresh_tokens set revoked_at=now() where id=? and user_id=? and revoked_at is null",id,actors.id(jwt));}
    @PostMapping("/logout") public void logout(@RequestBody RefreshRequest r){jdbc.update("update refresh_tokens set revoked_at=now() where token_hash=? and revoked_at is null",hash(r.refreshToken()));}
    private String randomToken(){byte[] bytes=new byte[48];new SecureRandom().nextBytes(bytes);return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);}
    private String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
    public record PasswordChange(@CredentialInput String currentPassword,@NewCredential String newPassword){ @Override public String toString(){ return "PasswordChange[credentials=REDACTED]"; } } public record PasswordChangeResponse(boolean changed,AuthController.TokenResponse authentication){} public record RefreshRequest(@NotBlank String refreshToken){} public record RefreshResponse(String refreshToken,OffsetDateTime expiresAt){} private record SessionRow(UUID id,UUID userId,String username,String clientType,long roleVersion){}
}
