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
class Uat002RoleManagementIntegrationTest {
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

    String createRole(String admin,String name,List<String> modules)throws Exception{
        var result=call("POST","/access-roles",Map.of("name",name+UUID.randomUUID(),"modules",modules,"pcAccess",true,"padAccess",false),admin);
        assertThat(result.status()).as(result.body().toString()).isEqualTo(200);return result.body().path("code").asText();
    }
    String refresh(String session)throws Exception{
        var reply=call("POST","/auth/refresh-tokens",null,session);assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);return reply.body().path("refreshToken").asText();
    }
    @Test void providerRoleIsProtectedAndDescriptionsExplainRealModuleScope()throws Exception{
        String factory=token(account("ADMIN_IT"),"PC"),nw=token(account("NW"),"PC");
        for(String path:List.of("/access-roles","/access-roles/options")){
            var list=call("GET",path+"?size=100",null,factory);assertThat(list.status()).isEqualTo(200);
            for(var row:list.body().path("items"))assertThat(row.path("code").asText()).isNotEqualTo("NW");
        }
        assertThat(call("GET","/access-roles/NW/history",null,factory).status()).isEqualTo(403);
        assertThat(call("PUT","/access-roles/NW",Map.of("modules",List.of("roles","users")),factory).status()).isEqualTo(403);
        var modules=call("GET","/modules?size=100",null,nw);assertThat(modules.status()).isEqualTo(200);
        for(var module:modules.body().path("items"))assertThat(module.path("description").asText()).isNotBlank();
        assertThat(call("POST","/access-roles",Map.of("name","Unsupported PAD "+UUID.randomUUID(),"modules",List.of("dashboard"),"padAccess",true),nw).status()).isEqualTo(400);
        String custom=createRole(nw,"Portal",List.of("dashboard"));UUID user=account(custom);
        var pad=call("POST","/auth/login",Map.of("username","uat-"+user,"password","UAT account secret","clientType","PAD"),null);assertThat(pad.status()).isEqualTo(403);
    }
    @Test void roleEditsRevokeOnlyHoldersAndHistoryRecordsBeforeAfterWithoutInventingNoopChanges()throws Exception{
        String admin=token(account("NW"),"PC"),code=createRole(admin,"Audit",List.of("dashboard"));
        UUID user=account(code);String old=token(user,"PC"),oldRefresh=refresh(old);
        String otherRole=createRole(admin,"Unaffected",List.of("dashboard")),other=token(account(otherRole),"PC");
        var update=call("PUT","/access-roles/"+code,Map.of("modules",List.of("reports"),"pcAccess",true,"padAccess",false),admin);assertThat(update.status()).as(update.body().toString()).isEqualTo(200);
        var rejected=call("GET","/auth/me",null,old);assertThat(rejected.status()).isEqualTo(401);assertThat(rejected.body().path("code").asText()).isEqualTo("ACCESS_CHANGED");
        assertThat(rejected.body().path("detail").asText()).isEqualTo("Your access has changed, please sign in again");
        var refreshReply=call("POST","/auth/refresh",Map.of("refreshToken",oldRefresh),null);assertThat(refreshReply.status()).isEqualTo(401);assertThat(refreshReply.body().path("code").asText()).isEqualTo("ACCESS_CHANGED");
        assertThat(call("GET","/auth/me",null,other).status()).isEqualTo(200);
        var login=call("POST","/auth/login",Map.of("username","uat-"+user,"password","UAT account secret","clientType","PC"),null);assertThat(login.status()).isEqualTo(200);String fresh=login.body().path("accessToken").asText();
        var profile=call("GET","/auth/me",null,fresh);assertThat(profile.status()).isEqualTo(200);assertThat(profile.body().path("modules").toString()).contains("reports").doesNotContain("dashboard");
        var events=call("GET","/access-roles/"+code+"/history",null,admin).body().path("items");assertThat(events.size()).isEqualTo(2);
        assertThat(events.get(0).path("before").path("modules").toString()).contains("dashboard");assertThat(events.get(0).path("after").path("modules").toString()).contains("reports");
        assertThat(events.get(0).path("before").path("moduleNames").path("dashboard").asText()).isEqualTo("Dashboard");assertThat(events.get(0).path("actor_name").asText()).startsWith("UAT NW");
        assertThat(call("PUT","/access-roles/"+code,Map.of("modules",List.of("reports"),"pcAccess",true,"padAccess",false),admin).status()).isEqualTo(200);
        assertThat(call("GET","/auth/me",null,fresh).status()).isEqualTo(200);assertThat(call("GET","/access-roles/"+code+"/history",null,admin).body().path("items").size()).isEqualTo(2);
    }
    @Test void changingPadAccessSignsOutExistingPadSessions()throws Exception{
        String admin=token(account("NW"),"PC");UUID first=account("PROCESS_MANAGER"),second=account("PROCESS_MANAGER");String one=token(first,"PAD"),two=token(second,"PAD"),rt=refresh(one);
        var role=call("GET","/access-roles?search=Process%20Manager&size=100",null,admin).body().path("items").get(0);var modules=new ArrayList<String>();role.path("modules").forEach(m->modules.add(m.asText()));
        try{
            assertThat(call("PUT","/access-roles/PROCESS_MANAGER",Map.of("modules",modules,"padAccess",false),admin).status()).isEqualTo(200);
            for(String session:List.of(one,two))assertThat(call("GET","/auth/me",null,session).body().path("code").asText()).isEqualTo("ACCESS_CHANGED");
            assertThat(call("POST","/auth/refresh",Map.of("refreshToken",rt),null).body().path("code").asText()).isEqualTo("ACCESS_CHANGED");
            assertThat(call("GET","/auth/me",null,admin).status()).isEqualTo(200);
        }finally{assertThat(call("PUT","/access-roles/PROCESS_MANAGER",Map.of("modules",modules,"padAccess",true),admin).status()).isEqualTo(200);}
    }
    @Test void deletionGuardsIncludeInactiveUsersAndDeletedRoleHistoryRemainsDiscoverable()throws Exception{
        String admin=token(account("NW"),"PC"),code=createRole(admin,"Deletable",List.of("dashboard"));UUID user=account(code);jdbc.update("update users set enabled=false where id=?",user);
        var refused=call("DELETE","/access-roles/"+code,null,admin);assertThat(refused.status()).isEqualTo(409);assertThat(refused.body().path("code").asText()).isEqualTo("ROLE_IN_USE");
        assertThat(call("DELETE","/access-roles/ADMIN_IT",null,admin).body().path("code").asText()).isEqualTo("BUILT_IN_ROLE");
        assertThat(call("PUT","/access-roles/ADMIN_IT",Map.of("modules",List.of("dashboard")),admin).status()).isEqualTo(400);
        assertThat(call("PUT","/users/"+user+"/roles",Map.of("role","SUPERVISOR"),admin).status()).isEqualTo(200);
        assertThat(call("DELETE","/access-roles/"+code,null,admin).status()).isEqualTo(200);
        assertThat(call("GET","/access-roles?includeInactive=true&search="+code,null,admin).body().path("items").size()).isEqualTo(1);
        assertThat(call("GET","/access-roles?search="+code,null,admin).body().path("items").size()).isZero();
        var history=call("GET","/access-roles/"+code+"/history",null,admin);assertThat(history.status()).isEqualTo(200);assertThat(history.body().path("items").get(0).path("after").path("active").asBoolean()).isFalse();
    }
    @Test void upgradingCustomRolesKeepsHistoryAndRevokesOldSessions(){
        String schema="uat002_upgrade_"+UUID.randomUUID().toString().replace("-","");
        String url=postgres.getJdbcUrl()+(postgres.getJdbcUrl().contains("?")?"&":"?")+"currentSchema="+schema;
        var source=new DriverManagerDataSource(url,postgres.getUsername(),postgres.getPassword());
        Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).target("24").load().migrate();
        var old=new JdbcTemplate(source);UUID role=UUID.randomUUID(),user=UUID.randomUUID();
        old.update("insert into roles(id,code,name,built_in,pc_access,pad_access) values (?,?,'Legacy custom',false,true,true)",role,"CUSTOM_"+UUID.randomUUID().toString().replace("-",""));
        old.update("insert into users(id,username,display_name,password_hash) values (?,'legacy','Legacy','not-a-login-credential')",user);
        old.update("insert into user_roles values (?,?)",user,role);
        old.update("insert into refresh_tokens(id,user_id,token_hash,expires_at,client_type) values (?,?,'legacy-hash',now()+interval '1 day','PAD')",UUID.randomUUID(),user);
        Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).load().migrate();
        assertThat(old.queryForObject("select pad_access from roles where id=?",Boolean.class,role)).isFalse();
        assertThat(old.queryForObject("select access_version from roles where id=?",Long.class,role)).isEqualTo(1L);
        assertThat(old.queryForObject("select count(*) from refresh_tokens where user_id=? and revoked_at is not null",Integer.class,user)).isEqualTo(1);
        assertThat(old.queryForObject("select detail->'before'->>'pad_access' from audit_log where object_id=?",String.class,role)).isEqualTo("true");
        assertThat(old.queryForObject("select detail->'after'->>'pad_access' from audit_log where object_id=?",String.class,role)).isEqualTo("false");
    }

    String padRole(String admin,String workflow,List<String> modules)throws Exception {
        var reply=call("POST","/access-roles",Map.of("name","PAD "+UUID.randomUUID(),"modules",modules,"pcAccess",!workflow.equals("PROCESS_EXECUTION"),"padAccess",true,"padWorkflow",workflow),admin);
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);
        assertThat(reply.body().path("pad_workflow").asText()).isEqualTo(workflow);
        return reply.body().path("code").asText();
    }
    List<String> preparationModules(){return List.of("newstyle","lots","process","tags","storage","trolleys");}
    @Test void customPadWorkflowsValidateModulesAndPreventExtraPrivileges()throws Exception {
        String admin=token(account("NW"),"PC");
        for(var invalid:List.of(
            Map.of("name","bad "+UUID.randomUUID(),"modules",List.of("reports"),"pcAccess",false,"padAccess",true,"padWorkflow","PROCESS_EXECUTION"),
            Map.of("name","bad "+UUID.randomUUID(),"modules",List.of(),"pcAccess",true,"padAccess",true,"padWorkflow","PROCESS_EXECUTION"),
            Map.of("name","bad "+UUID.randomUUID(),"modules",List.of("lots"),"padAccess",true,"padWorkflow","PREPARATION_DISPATCH"),
            Map.of("name","bad "+UUID.randomUUID(),"modules",List.of(),"padAccess",true,"padWorkflow","UNKNOWN"),
            Map.of("name","bad "+UUID.randomUUID(),"modules",List.of(),"padAccess",true,"padWorkflow","PROCESS_EXECUTION","permissions",List.of("ROLES"))))
            assertThat(call("POST","/access-roles",invalid,admin).status()).isEqualTo(400);
        String code=padRole(admin,"PROCESS_EXECUTION",List.of());UUID user=account(code);
        String pad=token(user,"PAD"),rt=refresh(pad);
        var profile=call("GET","/auth/me",null,pad);assertThat(profile.status()).isEqualTo(200);
        assertThat(profile.body().path("padWorkflow").asText()).isEqualTo("PROCESS_EXECUTION");
        assertThat(profile.body().path("permissions").toString()).contains("OPERATE","QC").doesNotContain("ROLES","CONFIGURE");
        assertThat(call("POST","/auth/login",Map.of("username","uat-"+user,"password","UAT account secret","clientType","PC"),null).status()).isEqualTo(403);
        var login=call("POST","/auth/login",Map.of("username","uat-"+user,"password","UAT account secret","clientType","PAD"),null);
        assertThat(login.status()).isEqualTo(200);assertThat(login.body().path("padWorkflow").asText()).isEqualTo("PROCESS_EXECUTION");
        assertThat(call("GET","/users",null,pad).status()).isEqualTo(403);
        assertThat(call("POST","/nfc-tags",Map.of("uid","DENIED","name","No"),pad).status()).isEqualTo(403);
        UUID station=station(),process=process(station),other=process(station());
        assertThat(call("PUT","/users/"+user+"/assignments",Map.of("processAssignments",List.of(Map.of("processId",process,"activeOnShift",true))),admin).status()).isEqualTo(200);
        assertThat(call("GET","/processes/"+process,null,pad).status()).isEqualTo(200);
        assertThat(call("GET","/processes/"+other,null,pad).status()).isEqualTo(403);
        // A failed workflow switch preserves assignments and the existing session.
        assertThat(call("PUT","/access-roles/"+code,Map.of("modules",preparationModules(),"pcAccess",true,"padAccess",true,"padWorkflow","PREPARATION_DISPATCH"),admin).status()).isEqualTo(400);
        assertThat(call("GET","/auth/me",null,pad).body().path("processAssignments").size()).isEqualTo(1);
        assertThat(call("PUT","/users/"+user+"/assignments",Map.of("processAssignments",List.of()),admin).status()).isEqualTo(200);
        assertThat(call("PUT","/access-roles/"+code,Map.of("modules",preparationModules(),"pcAccess",true,"padAccess",true,"padWorkflow","PREPARATION_DISPATCH"),admin).status()).isEqualTo(200);
        assertThat(call("GET","/auth/me",null,pad).body().path("code").asText()).isEqualTo("ACCESS_CHANGED");
        assertThat(call("POST","/auth/refresh",Map.of("refreshToken",rt),null).body().path("code").asText()).isEqualTo("ACCESS_CHANGED");
        var history=call("GET","/access-roles/"+code+"/history",null,admin).body().path("items").get(0);
        assertThat(history.path("before").path("pad_workflow").asText()).isEqualTo("PROCESS_EXECUTION");
        assertThat(history.path("after").path("pad_workflow").asText()).isEqualTo("PREPARATION_DISPATCH");
    }
    @Test void customPreparationRolesCreateOwnStylesAndDispatchWithoutAssignments()throws Exception {
        String admin=token(account("NW"),"PC"),code=padRole(admin,"PREPARATION_DISPATCH",preparationModules());
        UUID user=account(code),outsider=account(code);String pc=token(user,"PC"),pad=token(user,"PAD"),other=token(outsider,"PAD");
        UUID station=station(),process=process(station);
        jdbc.update("insert into stations(code,name,is_station_zero) values ('CUSTOM-ZERO','Preparation',true) on conflict do nothing");
        UUID zero=jdbc.queryForObject("select id from stations where is_station_zero",UUID.class);
        access.station(user,zero,true);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->access.station(user,station,true)).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        assertThat(call("PUT","/users/"+user+"/assignments",Map.of("processAssignments",List.of(Map.of("processId",process,"activeOnShift",true))),admin).status()).isEqualTo(400);
        var style=call("POST","/styles",Map.of("styleNumber","CUSTOM-"+UUID.randomUUID(),"processIds",List.of(process),"lotCount",1,"quantity",10),pc);
        assertThat(style.status()).as(style.body().toString()).isEqualTo(200);String styleId=style.body().path("id").asText();
        assertThat(call("POST","/styles/"+styleId+"/release",null,pc).status()).isEqualTo(200);
        var lots=call("GET","/styles/"+styleId+"/lots",null,pad);assertThat(lots.status()).isEqualTo(200);String lot=lots.body().path("items").get(0).path("id").asText();
        assertThat(call("GET","/lots/"+lot,null,other).status()).isEqualTo(403);
        UUID trolley=jdbc.queryForObject("insert into trolleys(code) values (?) returning id",UUID.class,"CUSTOM-"+UUID.randomUUID());
        var linked=call("PUT","/lots/"+lot+"/trolley",Map.of("trolleyId",trolley),pad);assertThat(linked.status()).as(linked.body().toString()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select status from lots where id=?::uuid",String.class,lot)).isEqualTo("DISPATCHED");
        assertThat(call("POST","/nfc-tags",Map.of("uid","CUSTOM-"+UUID.randomUUID(),"name","Custom workflow tag"),pad).status()).isEqualTo(200);
        String execution=jdbc.queryForObject("select pe.id::text from process_executions pe join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=?::uuid",String.class,lot);
        assertThat(call("POST","/process-executions/"+execution+"/start",Map.of("processNfcUid","anything"),pad).status()).isEqualTo(403);
        assertThat(call("GET","/access-roles/options?size=100",null,admin).body().path("items").toString()).contains("pad_workflow","PREPARATION_DISPATCH");
    }

}
