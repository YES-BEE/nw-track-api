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
class CurrentWorkFeedIntegrationTest {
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



    record Work(UUID owner,UUID process,UUID station,String lot,UUID visit,String number) {}
    Work dispatchBeforeManagerExists() throws Exception {
        UUID owner=account("STYLE_CONFIGURATOR"),station=station(),process=process(station);
        String pc=token(owner,"PC"),pad=token(owner,"PAD");
        var style=call("POST","/styles",Map.of("styleNumber","LATE-"+UUID.randomUUID(),"processIds",List.of(process),"lotCount",1,"quantity",100),pc);
        assertThat(style.status()).as(style.body().toString()).isEqualTo(200);
        String styleId=style.body().path("id").asText();assertThat(call("POST","/styles/"+styleId+"/release",null,pc).status()).isEqualTo(200);
        var lot=call("GET","/styles/"+styleId+"/lots",null,pad).body().path("items").get(0);String id=lot.path("id").asText();
        UUID trolley=jdbc.queryForObject("insert into trolleys(code) values (?) returning id",UUID.class,"FEED-"+UUID.randomUUID());
        var linked=call("PUT","/lots/"+id+"/trolley",Map.of("trolleyId",trolley),pad);assertThat(linked.status()).as(linked.body().toString()).isEqualTo(200);
        UUID visit=jdbc.queryForObject("select id from station_visits where lot_id=?::uuid and status='DISPATCHED'",UUID.class,id);
        return new Work(owner,process,station,id,visit,lot.path("lot_number").asText());
    }
    void assign(UUID user,UUID process){jdbc.update("insert into user_process_assignments(user_id,process_id,active_on_shift) values (?,?,true)",user,process);}
    Reply feed(String token,Work work) throws Exception{return call("GET","/notifications?status=DISPATCHED&search="+work.number(),null,token);}

    @Test void newlyCreatedManagerSeesCurrentWorkWithoutAStoredNotificationOrAnyGetSideEffects() throws Exception {
        Work work=dispatchBeforeManagerExists();UUID manager=account("PROCESS_MANAGER");assign(manager,work.process());String pad=token(manager,"PAD");
        Integer before=jdbc.queryForObject("select count(*) from notifications",Integer.class);
        var response=feed(pad,work);assertThat(response.status()).as(response.body().toString()).isEqualTo(200);
        assertThat(response.body().path("totalElements").asInt()).isEqualTo(1);
        var item=response.body().path("items").get(0);assertThat(item.path("id").asText()).isEqualTo(work.visit().toString());
        var payload=item.path("payload");assertThat(payload.path("lotId").asText()).isEqualTo(work.lot());
        assertThat(payload.path("lotStatus").asText()).isEqualTo("DISPATCHED");assertThat(payload.path("destinationStationId").asText()).isEqualTo(work.station().toString());
        assertThat(payload.path("createdAt").isIntegralNumber()).isTrue();assertThat(payload.path("processExecutions").size()).isEqualTo(1);
        assertThat(payload.path("processExecutions").get(0).path("process_id").asText()).isEqualTo(work.process().toString());
        assertThat(feed(pad,work).body().path("items").get(0).path("id").asText()).isEqualTo(work.visit().toString());
        assertThat(jdbc.queryForObject("select count(*) from notifications",Integer.class)).isEqualTo(before);
    }
    @Test void newAssignmentsAppearAndRemovedOrInactiveAssignmentsDoNotExposeCurrentWork() throws Exception {
        Work work=dispatchBeforeManagerExists();UUID manager=account("PROCESS_MANAGER");String pad=token(manager,"PAD");
        assertThat(feed(pad,work).body().path("totalElements").asInt()).isZero();assign(manager,work.process());
        assertThat(feed(pad,work).body().path("totalElements").asInt()).isEqualTo(1);
        UUID unrelated=process(work.station());jdbc.update("update user_process_assignments set process_id=? where user_id=?",unrelated,manager);
        assertThat(feed(pad,work).body().path("totalElements").asInt()).isZero();
        jdbc.update("update user_process_assignments set process_id=? where user_id=?",work.process(),manager);
        jdbc.update("update processes set active=false where id=?",work.process());assertThat(feed(pad,work).body().path("totalElements").asInt()).isZero();
        jdbc.update("update processes set active=true where id=?",work.process());jdbc.update("update stations set active=false where id=?",work.station());
        assertThat(feed(pad,work).body().path("totalElements").asInt()).isZero();
    }
    @Test void anExistingIncomingDeliveryIsReturnedOnceWithItsOriginalNotificationId() throws Exception {
        Work work=dispatchBeforeManagerExists();UUID manager=account("PROCESS_MANAGER");assign(manager,work.process());String pad=token(manager,"PAD"),id=UUID.randomUUID().toString();
        jdbc.update("insert into notifications(id,recipient_user_id,event_type,payload,source_event_id) select ?::uuid,?,'INCOMING_LOT',payload,id from outbox_events where aggregate_id=?::uuid and event_type='INCOMING_LOT'",id,manager,work.lot());
        var response=feed(pad,work);assertThat(response.status()).as(response.body().toString()).isEqualTo(200);
        assertThat(response.body().path("items").size()).isEqualTo(1);assertThat(response.body().path("items").get(0).path("id").asText()).isEqualTo(id);
    }
    @Test void customProcessWorkflowHasTheSameLateAssignmentVisibilityAndPreparationDoesNot() throws Exception {
        Work work=dispatchBeforeManagerExists();String admin=token(account("NW"),"PC");
        var role=call("POST","/access-roles",Map.of("name","Late execution "+UUID.randomUUID(),"modules",List.of(),"pcAccess",false,"padAccess",true,"padWorkflow","PROCESS_EXECUTION"),admin);
        assertThat(role.status()).as(role.body().toString()).isEqualTo(200);UUID manager=account(role.body().path("code").asText());assign(manager,work.process());
        assertThat(feed(token(manager,"PAD"),work).body().path("totalElements").asInt()).isEqualTo(1);
        assign(work.owner(),work.process());assertThat(feed(token(work.owner(),"PAD"),work).body().path("totalElements").asInt()).isZero();
    }
}
