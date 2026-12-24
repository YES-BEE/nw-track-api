package com.yesbee.nwtrack.auth;

import com.yesbee.nwtrack.users.ProcessAssignmentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
@Tag(name = "Authentication", description = "Local user authentication and JWT issuance")
public class AuthController {
    private final AuthenticationManager authenticationManager;
    private final AccessTokenService tokens;
    public AuthController(AuthenticationManager authenticationManager, AccessTokenService tokens) {
        this.authenticationManager=authenticationManager; this.tokens=tokens;
    }

    @PostMapping("/login")
    @Operation(summary = "Log in with the configured credential mode", description = "Verifies a credential matching the PIN or PASSWORD rules selected when the factory installation was bootstrapped. Initial/reset accounts must change their credential before application access.")
    @Transactional
    public TokenResponse login(@Valid @RequestBody LoginRequest request) {
        var account = tokens.lockAccount(request.username());
        try {
            authenticationManager.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(request.username(), request.password()));
        } catch (AuthenticationException ex) {
            throw new BadCredentialsException("Invalid username or credential");
        }
        return tokens.issue(account,request.clientType());
    }
    public record LoginRequest(@NotBlank String username, @CredentialInput String password,@NotBlank @Pattern(regexp="PC|PAD") String clientType) {
        @Override public String toString() { return "LoginRequest[credentials=REDACTED]"; }
    }
    public record TokenResponse(String accessToken, String tokenType, long expiresIn, String username, List<String> roles,List<ProcessAssignmentService.View> processAssignments,List<Map<String,Object>> modules,String padWorkflow) {}
}
