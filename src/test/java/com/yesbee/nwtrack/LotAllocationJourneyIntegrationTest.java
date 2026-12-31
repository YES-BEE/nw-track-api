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
class LotAllocationJourneyIntegrationTest {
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


    Map<String,Object> allocation(String unit,String total,String target,String mode){return Map.of("quantityUnit",unit,"totalQuantity",total,"targetLotSize",target,"mode",mode);}
    Reply style(String admin,UUID process,String unit,Object plan)throws Exception {
        var body=new LinkedHashMap<String,Object>();body.put("styleNumber","ALLOC-"+UUID.randomUUID());body.put("processIds",List.of(process));body.put("quantityUnit",unit);if(plan!=null)body.put("allocation",plan);return call("POST","/styles",body,admin);
    }
    @Test void decimalPlansSurviveStyleSaveAndReleaseWithAGroupAndExactQuantities()throws Exception{
        String admin=token(account("NW"),"PC");UUID process=process(station());
        var created=style(admin,process,"KG",allocation("KG","550","100","EQUAL"));assertThat(created.status()).as(created.body().toString()).isEqualTo(200);String style=created.body().path("id").asText();
        UUID releasing=account("NW");assertThat(call("POST","/styles/"+style+"/release",null,token(releasing,"PC")).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select distinct e.actor_id from lot_journey_events e join lots l on l.id=e.lot_id where l.style_id=?::uuid and e.event_type='PRODUCTION_RELEASED'",UUID.class,style)).isEqualTo(releasing);
        var lots=call("GET","/styles/"+style+"/lots?size=100",null,admin);assertThat(lots.status()).isEqualTo(200);assertThat(lots.body().path("items").size()).isEqualTo(6);
        assertThat(jdbc.queryForObject("select sum(quantity) from lots where style_id=?::uuid",java.math.BigDecimal.class,style)).isEqualByComparingTo("550.00");
        var lot=lots.body().path("items").get(0);assertThat(lot.path("quantity_unit").asText()).isEqualTo("KG");assertThat(lot.path("group_reference").asText()).contains("-G01");
        String id=lot.path("id").asText();assertThat(call("PUT","/lots/"+id,Map.of("quantity","90.25","reason","Verified weight"),admin).status()).isEqualTo(200);
        var journey=call("GET","/lots/"+id+"/journey",null,admin);assertThat(journey.status()).as(journey.body().toString()).isEqualTo(200);assertThat(journey.body().path("events").toString()).contains("QUANTITY_CHANGED","PRODUCTION_RELEASED");assertThat(journey.body().path("summary").path("original_quantity").decimalValue()).isEqualByComparingTo(lot.path("quantity").decimalValue());assertThat(journey.body().path("groupLots").size()).isEqualTo(6);
        assertThat(call("POST","/styles/"+style+"/lots",Map.of("allocation",allocation("PIECES","10","3","EQUAL")),admin).status()).isEqualTo(400);
    }
    @Test void styleUnitsAreFixedAndPiecesRequireWholeQuantities()throws Exception{
        String admin=token(account("NW"),"PC");UUID process=process(station());var created=style(admin,process,"PIECES",null);String style=created.body().path("id").asText();
        assertThat(call("PUT","/styles/"+style,Map.of("description","Same recipe","processIds",List.of(process),"quantityUnit","KG","lotCount",0),admin).status()).isEqualTo(400);
        assertThat(call("POST","/styles/"+style+"/release",null,admin).status()).isEqualTo(200);
        assertThat(call("POST","/styles/"+style+"/lots",Map.of("allocation",allocation("PIECES","10.5","3","EQUAL")),admin).status()).isEqualTo(400);
        var batch=call("POST","/styles/"+style+"/lots",Map.of("allocation",allocation("PIECES","10","3","EQUAL")),admin);assertThat(batch.status()).as(batch.body().toString()).isEqualTo(200);assertThat(batch.body().path("createdCount").asInt()).isEqualTo(4);
        String lot=batch.body().path("items").get(0).path("id").asText();assertThat(call("PUT","/lots/"+lot,Map.of("quantity","2.5","reason","Invalid fraction"),admin).status()).isEqualTo(400);
    }
    @Test void journeyAndLookupAreReadOnlyAndRespectLotAccess()throws Exception{
        String admin=token(account("NW"),"PC");UUID process=process(station());var created=style(admin,process,"KG",allocation("KG","100","100","FULL_REMAINDER"));String style=created.body().path("id").asText();call("POST","/styles/"+style+"/release",null,admin);
        var lot=call("GET","/styles/"+style+"/lots",null,admin).body().path("items").get(0);String id=lot.path("id").asText(),number=lot.path("lot_number").asText();
        int before=jdbc.queryForObject("select count(*) from lot_journey_events",Integer.class);
        assertThat(call("GET","/lot-lookup?query="+number,null,admin).status()).isEqualTo(200);assertThat(call("GET","/lots/"+id+"/journey",null,admin).status()).isEqualTo(200);assertThat(jdbc.queryForObject("select count(*) from lot_journey_events",Integer.class)).isEqualTo(before);
        UUID manager=account("PROCESS_MANAGER");String restricted=token(manager,"PAD");assertThat(call("GET","/lots/"+id+"/journey",null,restricted).status()).isEqualTo(403);assertThat(call("GET","/lot-lookup?query="+number,null,restricted).body().path("items").size()).isZero();
        UUID trolley=UUID.randomUUID();String code="JOURNEY-"+trolley;
        jdbc.update("insert into trolleys(id,code) values (?,?)",trolley,code);
        jdbc.update("insert into lot_trolley_assignments(id,lot_id,trolley_id,linked_by) values (?,?,?,?)",UUID.randomUUID(),UUID.fromString(id),trolley,manager);
        var hidden=call("GET","/lot-lookup?query="+code,null,restricted).body().path("items").get(0);
        assertThat(hidden.path("occupied").asBoolean()).isTrue();assertThat(hidden.path("lotId").isNull()).isTrue();
        jdbc.update("insert into user_process_assignments(user_id,process_id) values (?,?)",manager,process);
        assertThat(call("GET","/lots/"+id+"/journey",null,restricted).status()).isEqualTo(200);
        assertThat(call("GET","/lot-lookup?query="+code,null,restricted).body().path("items").get(0).path("lotId").asText()).isEqualTo(id);
        UUID preparer=account("STYLE_CONFIGURATOR");jdbc.update("update styles set created_by=? where id=?::uuid",preparer,style);
        for(String channel:List.of("PC","PAD")){
            var preparationJourney=call("GET","/lots/"+id+"/journey",null,token(preparer,channel));
            assertThat(preparationJourney.status()).as(preparationJourney.body().toString()).isEqualTo(200);
            assertThat(preparationJourney.body().path("qualityAvailable").asBoolean()).isFalse();
            assertThat(preparationJourney.body().path("quality").isEmpty()).isTrue();
        }


    }
    @Test void stationTotalsKeepKgDecimalsAndPiecesSeparate() throws Exception {
        String admin=token(account("NW"),"PC");UUID station=station(),process=process(station);
        for(String unit:List.of("KG","PIECES")){
            String quantity=unit.equals("KG")?"91.67":"3";
            var created=style(admin,process,unit,allocation(unit,quantity,"100","FULL_REMAINDER"));
            assertThat(call("POST","/styles/"+created.body().path("id").asText()+"/release",null,admin).status()).isEqualTo(200);
        }
        var display=call("GET","/displays/stations/"+station+"/overview",null,admin);
        assertThat(display.status()).as(display.body().toString()).isEqualTo(200);
        var summary=display.body().path("summary");assertThat(summary.path("targetQuantity").isNull()).isTrue();
        assertThat(summary.path("quantityTotals").size()).isEqualTo(2);
        assertThat(summary.path("quantityTotals").get(0).path("targetQuantity").decimalValue()).isEqualByComparingTo("91.67");
        assertThat(summary.path("quantityTotals").get(1).path("targetQuantity").asInt()).isEqualTo(3);
    }

}
