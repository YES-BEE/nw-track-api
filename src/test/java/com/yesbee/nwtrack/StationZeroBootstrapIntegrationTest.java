package com.yesbee.nwtrack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yesbee.nwtrack.auth.AccessTokenService;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.yesbee.nwtrack.auth.AccessPolicy;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "nwtrack.auth.credential-mode=PASSWORD","nwtrack.security.bootstrap-admin-password=Initial admin secret","nwtrack.outbox.enabled=false"})
@Testcontainers(disabledWithoutDocker=true)
class StationZeroBootstrapIntegrationTest {
    @Container static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:17-alpine");
    @DynamicPropertySource static void database(DynamicPropertyRegistry registry){
        registry.add("spring.datasource.url",postgres::getJdbcUrl);registry.add("spring.datasource.username",postgres::getUsername);
        registry.add("spring.datasource.password",postgres::getPassword);registry.add("spring.flyway.enabled",()->true);
        registry.add("spring.jpa.hibernate.ddl-auto",()->"validate");
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;
    @Autowired AccessTokenService tokens;
    @Autowired AccessPolicy access;
    @Autowired TransactionTemplate transaction;
    @LocalServerPort int port;
    record Reply(int status,JsonNode body){}
    Reply call(String method,String path,Object body,String token)throws Exception{
        var request=HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/v1"+path)).header("Content-Type","application/json");
        if(token!=null)request.header("Authorization","Bearer "+token);
        request.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        var response=HttpClient.newHttpClient().send(request.build(),HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(),response.body().isBlank()?json.nullNode():json.readTree(response.body()));
    }
    UUID account(String role){
        UUID id=UUID.randomUUID();
        jdbc.update("insert into users(id,username,display_name,password_hash) values (?,?,?,?)",id,"uat-"+id,"UAT "+role,passwords.encode("UAT account secret"));
        jdbc.update("insert into user_roles select ?,id from roles where code=?",id,role);return id;
    }
    String token(UUID id,String channel){return transaction.execute(status->tokens.issue(id,channel).accessToken());}
    UUID station(){return jdbc.queryForObject("insert into stations(code,name) values (?,?) returning id",UUID.class,"UAT-"+UUID.randomUUID(),"UAT station");}
    UUID process(UUID station){return jdbc.queryForObject("insert into processes(code,name,station_id) values (?,?,?) returning id",UUID.class,"UAT-"+UUID.randomUUID(),"UAT process",station);}



    @Autowired com.yesbee.nwtrack.config.StationZeroInitializer initializer;
    final org.springframework.boot.ApplicationArguments arguments=new org.springframework.boot.DefaultApplicationArguments(new String[0]);

    @Test void freshBootstrapProvidesOnePreparationStationWithoutARecipeProcess() throws Exception {
        UUID zero=jdbc.queryForObject("select id from stations where is_station_zero and active",UUID.class);
        initializer.run(arguments);initializer.run(arguments);
        assertThat(jdbc.queryForList("select id from stations where is_station_zero",UUID.class)).containsExactly(zero);
        assertThat(jdbc.queryForObject("select count(*) from processes where station_id=?",Integer.class,zero)).isZero();
    }

    @Test void missingStationIsRecreatedWithoutConvertingAnExistingProductionStation() throws Exception {
        var zero=jdbc.queryForMap("select id,code from stations where is_station_zero");
        jdbc.update("delete from stations where id=?",zero.get("id"));
        UUID production=jdbc.queryForObject("insert into stations(code,name) values ('S0','Production station') returning id",UUID.class);
        try {
            initializer.run(arguments);
            assertThat(jdbc.queryForObject("select is_station_zero from stations where id=?",Boolean.class,production)).isFalse();
            assertThat(jdbc.queryForObject("select name from stations where id=?",String.class,production)).isEqualTo("Production station");
            assertThat(jdbc.queryForObject("select code from stations where is_station_zero and active",String.class)).isNotEqualTo("S0");
        } finally {jdbc.update("delete from stations where id=?",production);}
    }

    @Test void padConfiguratorLinksAndDispatchesOwnLotsWithoutAnyStationOrProcessAssignment() throws Exception {
        UUID owner=account("STYLE_CONFIGURATOR");String pc=token(owner,"PC"),pad=token(owner,"PAD");
        UUID process=process(station());
        var style=call("POST","/styles",Map.of("styleNumber","PAD-"+UUID.randomUUID(),"processIds",List.of(process),"lotCount",2,"quantity",100),pc);
        assertThat(style.status()).as(style.body().toString()).isEqualTo(200);
        String styleId=style.body().path("id").asText();
        assertThat(call("POST","/styles/"+styleId+"/release",null,pc).status()).isEqualTo(200);
        var lots=call("GET","/styles/"+styleId+"/lots",null,pad).body().path("items");
        assertThat(lots.size()).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from user_station_grants where user_id=?",Integer.class,owner)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from user_process_assignments where user_id=?",Integer.class,owner)).isZero();
        for(int i=0;i<2;i++) {
            UUID trolley=UUID.randomUUID();String uid=("PAD-"+trolley).toUpperCase(Locale.ROOT);
            jdbc.update("insert into trolleys(id,code) values (?,?)",trolley,uid);
            jdbc.update("insert into nfc_tags(id,uid,name,asset_type,trolley_id,active) values (?,?,?,'TROLLEY',?,true)",UUID.randomUUID(),uid,uid,trolley);
            var scan=call("POST","/nfc/resolve",Map.of("uid",uid),pad);assertThat(scan.status()).as(scan.body().toString()).isEqualTo(200);
            String id=lots.get(i).path("id").asText();
            var result=i==0?call("PUT","/lots/"+id+"/trolley",Map.of("trolleyId",trolley),pad)
                :call("POST","/lots/"+id+"/trolley-link",Map.of("trolleyId",trolley),pad);
            assertThat(result.status()).as(result.body().toString()).isEqualTo(200);
            assertThat(jdbc.queryForObject("select status from lots where id=?::uuid",String.class,id)).isEqualTo("DISPATCHED");
            assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id=?::uuid and event_type='INCOMING_LOT'",Integer.class,id)).isEqualTo(1);
            assertThat(jdbc.queryForObject("select count(*) from lot_route_entries r join stations s on s.id=r.station_id where r.lot_id=?::uuid and s.is_station_zero",Integer.class,id)).isZero();
        }
    }

    @Test void inactiveStationKeepsItsIdentityAndProducesAnExplicitSetupError() throws Exception {
        UUID zero=jdbc.queryForObject("select id from stations where is_station_zero",UUID.class);
        UUID owner=account("STYLE_CONFIGURATOR");String pc=token(owner,"PC"),pad=token(owner,"PAD");
        var style=call("POST","/styles",Map.of("styleNumber","UNAVAILABLE-"+UUID.randomUUID(),"processIds",List.of(process(station())),"lotCount",1,"quantity",100),pc);
        String styleId=style.body().path("id").asText();call("POST","/styles/"+styleId+"/release",null,pc);
        String lot=call("GET","/styles/"+styleId+"/lots",null,pad).body().path("items").get(0).path("id").asText();
        UUID trolley=jdbc.queryForObject("insert into trolleys(code) values (?) returning id",UUID.class,"IDLE-"+UUID.randomUUID());
        jdbc.update("update stations set active=false where id=?",zero);
        try {
            initializer.run(arguments);
            assertThat(jdbc.queryForObject("select active from stations where id=?",Boolean.class,zero)).isFalse();
            var failure=call("PUT","/lots/"+lot+"/trolley",Map.of("trolleyId",trolley),pad);
            assertThat(failure.status()).as(failure.body().toString()).isEqualTo(409);
            assertThat(failure.body().path("code").asText()).isEqualTo("STATION_ZERO_UNAVAILABLE");
            assertThat(jdbc.queryForObject("select count(*) from lot_trolley_assignments where lot_id=?::uuid",Integer.class,lot)).isZero();
        } finally {jdbc.update("update stations set active=true where id=?",zero);}
    }
}
