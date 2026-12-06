package com.yesbee.nwtrack.auth;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth/credential-policy")
@Tag(name = "Authentication")
public class CredentialPolicyController {
    private final CredentialPolicyService policy;
    public CredentialPolicyController(CredentialPolicyService policy) { this.policy = policy; }

    @GetMapping
    @SecurityRequirements
    @Operation(summary = "Discover credential rules before login", description = "Public configuration only. Top-level rules apply to new credentials; existingCredential rules apply to login and current-credential verification during transitions. No account data or secrets are returned.")
    public ResponseEntity<CredentialPolicyService.View> policy() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(policy.view());
    }
}
