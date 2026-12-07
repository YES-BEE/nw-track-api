package com.yesbee.nwtrack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
        "nwtrack.auth.credential-mode=PASSWORD", "nwtrack.security.bootstrap-admin-password=Initial admin secret",
        "nwtrack.outbox.enabled=false"})
@Testcontainers(disabledWithoutDocker=true)
class CredentialPasswordIntegrationTest {
    @Container static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:17-alpine");
    @DynamicPropertySource static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",postgres::getJdbcUrl);
        registry.add("spring.datasource.username",postgres::getUsername);
        registry.add("spring.datasource.password",postgres::getPassword);
        registry.add("spring.flyway.enabled",()->true);
        registry.add("spring.jpa.hibernate.ddl-auto",()->"validate");
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder hashes;
    @Autowired JwtDecoder decoder;
    @LocalServerPort int port;
    private record Reply(int status,JsonNode body) {}

    private Reply call(String method,String path,Object body,String token) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/v1"+path)).header("Content-Type","application/json");
        if(token!=null)request.header("Authorization","Bearer "+token);
        request.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        var response=HttpClient.newHttpClient().send(request.build(),HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(),response.body().isBlank()?json.nullNode():json.readTree(response.body()));
    }

    private String admin() throws Exception {
        boolean pending=jdbc.queryForObject("select must_change_password from users where username='admin'",Boolean.class);
        String secret=pending?"Initial admin secret":"Changed admin secret";
        Reply login=call("POST","/auth/login",Map.of("username","admin","password",secret,"clientType","PC"),null);
        assertThat(login.status()).as(login.body().toString()).isEqualTo(200);
        String token=login.body().path("accessToken").asText();
        if(!pending)return token;
        Reply change=call("POST","/auth/change-password",Map.of("currentPassword",secret,"newPassword","Changed admin secret"),token);
        assertThat(change.status()).as(change.body().toString()).isEqualTo(200);
        return change.body().path("authentication").path("accessToken").asText();
    }

    @Test void givenPasswordModeWhenCreatingAndResettingThenNewCredentialsUsePasswordRules() throws Exception {
        Reply policy=call("GET","/auth/credential-policy",null,null);
        assertThat(policy.status()).isEqualTo(200);
        assertThat(policy.body().path("mode").asText()).isEqualTo("PASSWORD");
        assertThat(policy.body().path("minLength").asInt()).isEqualTo(12);
        assertThat(policy.body().path("maxLength").asInt()).isEqualTo(128);
        assertThat(policy.body().path("digitsOnly").asBoolean()).isFalse();
        String token=admin(),name="password-user-"+UUID.randomUUID();
        for(Object invalid:new Object[]{"0123"," ".repeat(20),"x".repeat(129),123456789012L}) {
            assertThat(call("POST","/users",Map.of("username",name,"displayName","Password user","initialPassword",invalid,"role","PRODUCTION_MANAGER"),token).status()).isEqualTo(400);
        }
        Reply created=call("POST","/users",Map.of("username",name,"displayName","Password user","initialPassword"," Initial user secret ","role","PRODUCTION_MANAGER"),token);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        String id=created.body().path("id").asText();
        assertThat(created.body().path("initial_password_expires_at").isNull()).isTrue();
        assertThat(call("PUT","/users/"+id+"/password",Map.of("temporaryPassword","0123"),token).status()).isEqualTo(400);
        assertThat(call("PUT","/users/"+id+"/password",Map.of("temporaryPassword"," Initial user secret "),token).status()).isEqualTo(400);
        assertThat(call("PUT","/users/"+id+"/password",Map.of("temporaryPassword"," Reset user secret "),token).status()).isEqualTo(200);
        Reply login=call("POST","/auth/login",Map.of("username",name,"password"," Reset user secret ","clientType","PC"),null);
        assertThat(login.status()).isEqualTo(200);
        String limited=login.body().path("accessToken").asText();
        assertThat(call("POST","/auth/refresh-tokens",null,limited).status()).isEqualTo(403);
        assertThat(call("POST","/auth/change-password",Map.of("currentPassword"," Reset user secret ","newPassword","0123"),limited).status()).isEqualTo(400);
    }

    @Test void givenPasswordFactoryWhenSigningInAndChangingCredentialsThenOnlyPasswordRulesApply() throws Exception {
        String administrator=admin(),name="password-factory-"+UUID.randomUUID();
        String initialPassword=" Initial user secret ";
        Reply created=call("POST","/users",Map.of("username",name,"displayName","Password user",
                "initialPassword",initialPassword,"role","PRODUCTION_MANAGER"),administrator);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        assertThat(created.body().has("credential_upgrade_required")).isFalse();
        String user=created.body().path("id").asText();
        assertThat(call("POST","/auth/login",Map.of("username",name,"password","0482","clientType","PC"),null).status()).isEqualTo(400);
        Reply login=call("POST","/auth/login",Map.of("username",name,"password",initialPassword,"clientType","PC"),null);
        assertThat(login.status()).as(login.body().toString()).isEqualTo(200);
        String limited=login.body().path("accessToken").asText();
        assertThat(decoder.decode(limited).getClaims()).containsKey("credentialVersion").doesNotContainKey("credentialPolicyVersion");
        JsonNode profile=call("GET","/auth/me",null,limited).body();
        assertThat(profile.path("must_change_password").asBoolean()).isTrue();
        assertThat(profile.has("credential_upgrade_required")).isFalse();
        assertThat(call("GET","/trolleys",null,limited).status()).isEqualTo(403);
        assertThat(call("POST","/auth/refresh-tokens",null,limited).status()).isEqualTo(403);
        assertThat(call("POST","/auth/change-password",Map.of("currentPassword","0482","newPassword"," New user secret "),limited).status()).isEqualTo(400);
        assertThat(call("POST","/auth/change-password",Map.of("currentPassword",initialPassword,"newPassword","0482"),limited).status()).isEqualTo(400);
        String password=" Changed user secret ";
        Reply changed=call("POST","/auth/change-password",Map.of("currentPassword",initialPassword,"newPassword",password),limited);
        assertThat(changed.status()).as(changed.body().toString()).isEqualTo(200);
        String active=changed.body().path("authentication").path("accessToken").asText();
        assertThat(call("GET","/auth/me",null,limited).status()).isEqualTo(401);
        JsonNode updated=call("GET","/auth/me",null,active).body();
        assertThat(updated.path("must_change_password").asBoolean()).isFalse();
        assertThat(updated.has("credential_upgrade_required")).isFalse();
        assertThat(call("POST","/auth/refresh-tokens",null,active).status()).isEqualTo(200);
        assertThat(call("GET","/users/"+user,null,administrator).body().path("must_change_password").asBoolean()).isFalse();
        String stored=jdbc.queryForObject("select password_hash from users where id=?",String.class,UUID.fromString(user));
        assertThat(hashes.matches(password,stored)).isTrue();
        assertThat(hashes.matches(password.trim(),stored)).isFalse();
        assertThat(call("POST","/auth/login",Map.of("username",name,"password",password.trim(),"clientType","PC"),null).status()).isEqualTo(401);
    }
}
