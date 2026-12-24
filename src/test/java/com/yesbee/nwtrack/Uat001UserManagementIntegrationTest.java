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
import org.assertj.core.api.Assertions;
import org.springframework.security.access.AccessDeniedException;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "nwtrack.auth.credential-mode=PASSWORD","nwtrack.security.bootstrap-admin-password=Initial admin secret","nwtrack.outbox.enabled=false"})
@Testcontainers(disabledWithoutDocker=true)
class Uat001UserManagementIntegrationTest {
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

    @Test void factoryAdminCannotDiscoverReadOrMutateProviderAccountsOrAssignProviderRole()throws Exception{
        UUID nw=account("NW"),admin=account("ADMIN_IT"),factory=account("PRODUCTION_MANAGER");String pc=token(admin,"PC");
        var users=call("GET","/users?size=100",null,pc);assertThat(users.status()).isEqualTo(200);
        for(JsonNode user:users.body().path("items"))assertThat(user.path("role").asText()).isNotEqualTo("NW");
        assertThat(call("GET","/users/"+nw,null,pc).status()).isEqualTo(403);
        assertThat(call("GET","/users/"+nw+"/history",null,pc).status()).isEqualTo(403);
        assertThat(call("DELETE","/users/"+nw,null,pc).status()).isEqualTo(403);
        assertThat(call("PUT","/users/"+nw+"/password",Map.of("temporaryPassword","Changed account secret"),pc).status()).isEqualTo(403);
        assertThat(call("PUT","/users/"+nw+"/assignments",Map.of("stationAssignments",List.of()),pc).status()).isEqualTo(403);
        assertThat(call("PUT","/users/"+nw+"/status",Map.of("status","INACTIVE"),pc).status()).isEqualTo(403);
        assertThat(call("PUT","/users/"+factory+"/roles",Map.of("role","NW"),pc).status()).isEqualTo(403);
        assertThat(call("POST","/users",Map.of("username","forbidden-"+UUID.randomUUID(),"displayName","No","initialPassword","Initial account secret","role","NW"),pc).status()).isEqualTo(403);
        var options=call("GET","/access-roles/options?size=100",null,pc);
        assertThat(options.body().path("items").toString()).doesNotContain("\"NW\"");
        assertThat(call("GET","/users/"+nw,null,token(nw,"PC")).status()).isEqualTo(200);
        assertThat(call("GET","/users/"+factory,null,pc).status()).isEqualTo(200);
    }

    @Test void inactiveFiltersHaveCorrectTotalsAndUserHistoryNeverContainsCredentials()throws Exception{
        String pc=token(account("NW"),"PC");String name="find-"+UUID.randomUUID();
        var created=call("POST","/users",Map.of("username",name,"displayName","Find inactive","initialPassword","Initial account secret","role","PRODUCTION_MANAGER","status","INACTIVE"),pc);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);String id=created.body().path("id").asText();
        var page=call("GET","/users?status=INACTIVE&role=PRODUCTION_MANAGER&search="+name+"&size=10",null,pc);
        assertThat(page.body().path("totalElements").asInt()).isEqualTo(1);assertThat(page.body().path("items").get(0).path("id").asText()).isEqualTo(id);
        assertThat(call("GET","/users?status=ACTIVE&search="+name,null,pc).body().path("totalElements").asInt()).isZero();
        assertThat(call("PUT","/users/"+id+"/password",Map.of("temporaryPassword","Reset account secret"),pc).status()).isEqualTo(200);
        var history=call("GET","/users/"+id+"/history",null,pc);assertThat(history.status()).isEqualTo(200);
        assertThat(history.body().path("totalElements").asInt()).isEqualTo(2);
        assertThat(history.body().toString()).contains("CREATED","PIN_RESET").doesNotContain("Initial account secret","Reset account secret","password_hash");
    }

    @Test void deactivationIsExplainedAndReactivationDoesNotReviveAccessOrRefreshSessions()throws Exception{
        String pc=token(account("NW"),"PC");UUID user=account("PRODUCTION_MANAGER");String old=token(user,"PC");
        String refresh=call("POST","/auth/refresh-tokens",null,old).body().path("refreshToken").asText();
        assertThat(call("PUT","/users/"+user+"/status",Map.of("status","INACTIVE"),pc).status()).isEqualTo(200);
        var disabled=call("GET","/auth/me",null,old);assertThat(disabled.status()).isEqualTo(401);
        assertThat(disabled.body().path("code").asText()).isEqualTo("ACCOUNT_DEACTIVATED");
        assertThat(call("POST","/auth/refresh",Map.of("refreshToken",refresh),null).body().path("code").asText()).isEqualTo("ACCOUNT_DEACTIVATED");
        assertThat(call("PUT","/users/"+user+"/status",Map.of("status","ACTIVE"),pc).status()).isEqualTo(200);
        assertThat(call("GET","/auth/me",null,old).status()).isEqualTo(401);
        assertThat(call("POST","/auth/refresh",Map.of("refreshToken",refresh),null).status()).isEqualTo(401);
        String username=jdbc.queryForObject("select username from users where id=?",String.class,user);
        assertThat(call("POST","/auth/login",Map.of("username",username,"password","UAT account secret","clientType","PC"),null).status()).isEqualTo(200);
    }

    @Test void selfDeactivationIsBlockedThroughEveryStatusPath()throws Exception{
        UUID admin=account("NW");String pc=token(admin,"PC");String name=jdbc.queryForObject("select username from users where id=?",String.class,admin);
        assertThat(call("DELETE","/users/"+admin,null,pc).body().path("code").asText()).isEqualTo("SELF_DEACTIVATION");
        assertThat(call("PUT","/users/"+admin+"/status",Map.of("status","INACTIVE"),pc).body().path("code").asText()).isEqualTo("SELF_DEACTIVATION");
        assertThat(call("PUT","/users/"+admin,Map.of("username",name,"displayName","Self","role","NW","status","INACTIVE","processAssignments",List.of()),pc).body().path("code").asText()).isEqualTo("SELF_DEACTIVATION");
    }

    @Test void lastActiveProviderCannotBeDemotedEvenThroughRoleAssignment()throws Exception{
        UUID nw=account("NW");String pc=token(nw,"PC");
        var others=jdbc.queryForList("select u.id from users u join user_roles ur on ur.user_id=u.id join roles r on r.id=ur.role_id where r.code='NW' and u.enabled and u.id<>?",UUID.class,nw);
        try {
            for(UUID id:others)jdbc.update("update users set enabled=false where id=?",id);
            var refused=call("PUT","/users/"+nw+"/roles",Map.of("role","ADMIN_IT"),pc);
            assertThat(refused.status()).isEqualTo(409);assertThat(refused.body().path("code").asText()).isEqualTo("LAST_ACTIVE_NW");
        }finally{for(UUID id:others)jdbc.update("update users set enabled=true where id=?",id);}
    }

    @Test void stationGrantsIncludeFutureProcessesAndSpecificGrantsCannotOperateOtherProcesses()throws Exception{
        String pc=token(account("NW"),"PC");UUID manager=account("PROCESS_MANAGER"),one=station(),two=station();
        UUID a=process(one),b=process(two),c=process(two);
        var result=call("PUT","/users/"+manager+"/assignments",Map.of("stationAssignments",List.of(
            Map.of("stationId",one,"allProcesses",true,"processIds",List.of()),Map.of("stationId",two,"allProcesses",false,"processIds",List.of(b)))),pc);
        assertThat(result.status()).as(result.body().toString()).isEqualTo(200);
        UUID later=process(one);String pad=token(manager,"PAD");var profile=call("GET","/auth/me",null,pad);
        var ids=new ArrayList<String>();profile.body().path("processAssignments").forEach(item->{ids.add(item.path("processId").asText());assertThat(item.path("activeOnShift").asBoolean()).isTrue();});
        assertThat(ids).contains(a.toString(),later.toString(),b.toString()).doesNotContain(c.toString());
        assertThat(call("GET","/processes/"+c,null,pad).status()).isEqualTo(403);
        assertThat(call("GET","/processes/"+later,null,pad).status()).isEqualTo(200);
    }

    @Test void explicitProcessSelectionsReplaceBroadStationGrantsAndDoNotIncludeFutureProcesses()throws Exception{
        String pc=token(account("NW"),"PC");UUID manager=account("PROCESS_MANAGER"),station=station();
        UUID selected=process(station),unselected=process(station);
        assertThat(call("PUT","/users/"+manager+"/assignments",Map.of("stationAssignments",List.of(Map.of("stationId",station,"allProcesses",true,"processIds",List.of()))),pc).status()).isEqualTo(200);
        var saved=call("PUT","/users/"+manager+"/assignments",Map.of("processAssignments",List.of(Map.of("processId",selected,"activeOnShift",true))),pc);
        assertThat(saved.status()).as(saved.body().toString()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from user_station_grants where user_id=? and all_processes",Integer.class,manager)).isZero();
        UUID later=process(station);String pad=token(manager,"PAD");var profile=call("GET","/auth/me",null,pad);
        assertThat(profile.body().path("processAssignments").size()).isEqualTo(1);
        assertThat(profile.body().path("processAssignments").get(0).path("processId").asText()).isEqualTo(selected.toString());
        assertThat(call("GET","/processes/"+selected,null,pad).status()).isEqualTo(200);
        assertThat(call("GET","/processes/"+unselected,null,pad).status()).isEqualTo(403);
        assertThat(call("GET","/processes/"+later,null,pad).status()).isEqualTo(403);
    }

    @Test void styleConfiguratorLoadsAtStationZeroWithoutAnyAssignment()throws Exception{
        String pc=token(account("NW"),"PC");UUID user=account("STYLE_CONFIGURATOR");UUID other=station();
        assertThat(call("PUT","/users/"+user+"/assignments",Map.of("stationAssignments",List.of(Map.of("stationId",other,"allProcesses",true,"processIds",List.of()))),pc).status()).isEqualTo(400);
        jdbc.update("insert into stations(code,name,is_station_zero) values ('UAT-ZERO','Preparation',true) on conflict do nothing");
        UUID zero=jdbc.queryForObject("select id from stations where is_station_zero",UUID.class);
        var accepted=call("PUT","/users/"+user+"/assignments",Map.of("stationAssignments",List.of(Map.of("stationId",zero,"allProcesses",true,"processIds",List.of()))),pc);
        assertThat(accepted.status()).as(accepted.body().toString()).isEqualTo(400);
        assertThat(call("GET","/users/"+user,null,pc).body().path("stationAssignments").size()).isZero();
        access.station(user,zero,true);
        Assertions.assertThatThrownBy(()->access.station(user,other,true)).isInstanceOf(AccessDeniedException.class);
    }
}
