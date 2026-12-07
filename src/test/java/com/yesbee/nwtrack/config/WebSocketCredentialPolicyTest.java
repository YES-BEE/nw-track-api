package com.yesbee.nwtrack.config;

import com.yesbee.nwtrack.auth.AccessPolicy;
import com.yesbee.nwtrack.auth.CredentialPolicyService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebSocketCredentialPolicyTest {
    private Message<byte[]> subscription() {
        var headers=StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
        headers.setUser(new JwtAuthenticationToken(Jwt.withTokenValue("token").header("alg","HS256")
                .subject("operator").claim("clientType","PC").claim("roles",List.of("NW")).build()));
        headers.setDestination("/user/queue/events");
        return MessageBuilder.createMessage(new byte[0],headers.getMessageHeaders());
    }

    private ChannelInterceptor interceptor(AccessPolicy access,JdbcTemplate jdbc,CredentialPolicyService credentials) {
        var registration=mock(ChannelRegistration.class);
        new WebSocketConfig(new String[]{"http://localhost"},access,jdbc,credentials).configureClientInboundChannel(registration);
        var captured=ArgumentCaptor.forClass(ChannelInterceptor.class);
        verify(registration).interceptors(captured.capture());
        return captured.getValue();
    }

    @Test void givenAnInitialOrResetCredentialWhenSubscribingThenLiveDataRequiresTheMandatoryChange() {
        var access=mock(AccessPolicy.class);var jdbc=mock(JdbcTemplate.class);var credentials=mock(CredentialPolicyService.class);
        UUID user=UUID.randomUUID();
        when(jdbc.queryForObject("select id from users where lower(username)=lower(?) and enabled",UUID.class,"operator")).thenReturn(user);
        when(credentials.requiresChange(user)).thenReturn(true);
        assertThatThrownBy(()->interceptor(access,jdbc,credentials).preSend(subscription(),mock(MessageChannel.class)))
                .isInstanceOf(AccessDeniedException.class).hasMessageContaining("credential");
    }

    @Test void givenCompliantCredentialWhenSubscribingThenExistingReadAccessStillWorks() {
        var access=mock(AccessPolicy.class);var jdbc=mock(JdbcTemplate.class);var credentials=mock(CredentialPolicyService.class);
        UUID user=UUID.randomUUID();
        when(jdbc.queryForObject("select id from users where lower(username)=lower(?) and enabled",UUID.class,"operator")).thenReturn(user);
        when(access.effectivePermissions(user,"PC")).thenReturn(List.of("READ"));
        when(access.role(user)).thenReturn("NW");
        Message<?> message=subscription();
        assertThat(interceptor(access,jdbc,credentials).preSend(message,mock(MessageChannel.class))).isSameAs(message);
    }
}
