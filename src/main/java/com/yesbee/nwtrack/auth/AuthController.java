package com.yesbee.nwtrack.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import com.yesbee.nwtrack.users.ProcessAssignmentService;
import jakarta.validation.constraints.Pattern;
import java.util.Map;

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
    @Operation(summary = "Log in with a PIN", description = "Authenticates username plus a four-digit PIN string for PC or PAD and returns a bearer JWT. Initial/reset accounts must change their PIN before application access.")
    @org.springframework.transaction.annotation.Transactional
    public TokenResponse login(@Valid @RequestBody LoginRequest request) {
        var account = tokens.lockAccount(request.username());
        authenticationManager.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(request.username(), request.password()));
        return tokens.issue(account,request.clientType());
    }
    public record LoginRequest(@NotBlank String username, @Pin String password,@NotBlank @Pattern(regexp="PC|PAD") String clientType) {
        @Override public String toString() { return "LoginRequest[credentials=REDACTED]"; }
    }
    public record TokenResponse(String accessToken, String tokenType, long expiresIn, String username, List<String> roles,List<ProcessAssignmentService.View> processAssignments,List<Map<String,Object>> modules) {}
}
