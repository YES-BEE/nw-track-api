package com.yesbee.nwtrack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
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
    @Autowired JwtEncoder encoder;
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

    @Test void givenAnExistingPinWhenSwitchingToPasswordThenItAuthenticatesOnlyForUpgrade() throws Exception {
        UUID user=UUID.randomUUID();String name="old-pin-"+user;
        jdbc.update("insert into users(id,username,display_name,password_hash,enabled,must_change_password) values (?,?,?, ?,true,false)",user,name,"Existing PIN user",hashes.encode("0482"));
        jdbc.update("insert into user_roles(user_id,role_id) select ?,id from roles where code='PRODUCTION_MANAGER'",user);
        Reply login=call("POST","/auth/login",Map.of("username",name,"password","0482","clientType","PC"),null);
        assertThat(login.status()).as(login.body().toString()).isEqualTo(200);
        String limited=login.body().path("accessToken").asText();
        JsonNode profile=call("GET","/auth/me",null,limited).body();
        assertThat(profile.path("must_change_password").asBoolean()).isTrue();
        assertThat(profile.path("credential_upgrade_required").asBoolean()).isTrue();
        assertThat(call("GET","/trolleys",null,limited).status()).isEqualTo(403);
        assertThat(call("POST","/auth/refresh-tokens",null,limited).status()).isEqualTo(403);
        String raw=UUID.randomUUID().toString();
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        jdbc.update("insert into refresh_tokens(id,user_id,token_hash,expires_at,client_type) values (?,?,?,now()+interval '1 day','PC')",UUID.randomUUID(),user,hash);
        assertThat(call("POST","/auth/refresh",Map.of("refreshToken",raw),null).status()).isEqualTo(401);
        var claims=JwtClaimsSet.builder().subject(name).issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(900))
                .claim("accountId",user.toString()).claim("credentialVersion",0).claim("credentialPolicyVersion","PIN:4:4:ASCII:v1").claim("clientType","PC").build();
        String stale=encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),claims)).getTokenValue();
        assertThat(call("GET","/auth/me",null,stale).status()).isEqualTo(401);
        String password=" After switch secret ";
        Reply changed=call("POST","/auth/change-password",Map.of("currentPassword","0482","newPassword",password),limited);
        assertThat(changed.status()).as(changed.body().toString()).isEqualTo(200);
        String active=changed.body().path("authentication").path("accessToken").asText();
        assertThat(call("GET","/auth/me",null,limited).status()).isEqualTo(401);
        JsonNode upgraded=call("GET","/auth/me",null,active).body();
        assertThat(upgraded.path("must_change_password").asBoolean()).isFalse();
        assertThat(upgraded.path("credential_upgrade_required").asBoolean()).isFalse();
        assertThat(call("POST","/auth/refresh-tokens",null,active).status()).isEqualTo(200);
        String stored=jdbc.queryForObject("select password_hash from users where id=?",String.class,user);
        assertThat(hashes.matches(password,stored)).isTrue();
        assertThat(hashes.matches(password.trim(),stored)).isFalse();
        assertThat(call("POST","/auth/login",Map.of("username",name,"password",password.trim(),"clientType","PC"),null).status()).isEqualTo(401);
    }
}
