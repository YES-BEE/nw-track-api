package com.yesbee.nwtrack.auth;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AuthControllerTest {
    @Test void givenIncorrectCredentialsWhenAuthenticatingThenNoInternalFailureDetailsAreExposed() {
        var manager=mock(AuthenticationManager.class);
        var tokens=mock(AccessTokenService.class);
        when(tokens.lockAccount("operator1")).thenReturn(UUID.randomUUID());
        when(manager.authenticate(any())).thenThrow(new BadCredentialsException("Internal account detail"));
        assertThatThrownBy(()->new AuthController(manager,tokens).login(new AuthController.LoginRequest("operator1","incorrect","PC")))
                .isInstanceOf(BadCredentialsException.class)
                .hasMessage("Invalid username or credential");
        verify(tokens,never()).issue(any(),any());
    }
    @Test void locksAccountBeforeAuthenticationAndReturnsIssuedSession() {
        var manager=mock(AuthenticationManager.class);
        var tokens=mock(AccessTokenService.class);
        UUID account=UUID.randomUUID();
        when(tokens.lockAccount("operator1")).thenReturn(account);
        var expected=new AuthController.TokenResponse("signed.jwt","Bearer",900,"operator1",List.of("PROCESS_MANAGER"),List.of(),List.of(),"PROCESS_EXECUTION");
        when(tokens.issue(account,"PAD")).thenReturn(expected);
        var response=new AuthController(manager,tokens).login(new AuthController.LoginRequest("operator1","0123","PAD"));
        assertThat(response).isEqualTo(expected);
        var order=inOrder(tokens,manager);
        order.verify(tokens).lockAccount("operator1");
        order.verify(manager).authenticate(UsernamePasswordAuthenticationToken.unauthenticated("operator1","0123"));
        order.verify(tokens).issue(account,"PAD");
    }
}
