package com.yesbee.nwtrack.auth;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AuthControllerTest {
    @Test void locksAccountBeforeAuthenticationAndReturnsIssuedSession() {
        var manager=mock(AuthenticationManager.class);
        var tokens=mock(AccessTokenService.class);
        UUID account=UUID.randomUUID();
        when(tokens.lockAccount("operator1")).thenReturn(account);
        var expected=new AuthController.TokenResponse("signed.jwt","Bearer",900,"operator1",List.of("PROCESS_MANAGER"),List.of(),List.of());
        when(tokens.issue(account,"PAD")).thenReturn(expected);
        var response=new AuthController(manager,tokens).login(new AuthController.LoginRequest("operator1","0123","PAD"));
        assertThat(response).isEqualTo(expected);
        var order=inOrder(tokens,manager);
        order.verify(tokens).lockAccount("operator1");
        order.verify(manager).authenticate(UsernamePasswordAuthenticationToken.unauthenticated("operator1","0123"));
        order.verify(tokens).issue(account,"PAD");
    }
}