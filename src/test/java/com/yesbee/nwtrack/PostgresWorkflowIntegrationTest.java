package com.yesbee.nwtrack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yesbee.nwtrack.masterdata.NfcAssetService;
import com.yesbee.nwtrack.notification.NotificationService;
import com.yesbee.nwtrack.production.LotTrolleyService;
import com.yesbee.nwtrack.production.ProductionService;
import com.yesbee.nwtrack.production.StyleRevisionService;
import com.yesbee.nwtrack.qc.QcService;
import com.yesbee.nwtrack.shared.BusinessRuleException;
import com.yesbee.nwtrack.shared.Pages;
import com.yesbee.nwtrack.storage.StorageUnitService;
import com.yesbee.nwtrack.workflow.LotProgressSql;
import com.yesbee.nwtrack.workflow.OperationsController;
import com.yesbee.nwtrack.workflow.OperationsService;
import com.yesbee.nwtrack.workflow.PlacementService;
import com.yesbee.nwtrack.workflow.ProcessMachineService;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.yesbee.nwtrack.config.LegacyFlywayMigrationStrategy;
import com.yesbee.nwtrack.shared.ApiPage;
import java.util.Objects;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers(disabledWithoutDocker = true)
class PostgresWorkflowIntegrationTest {
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    @DynamicPropertySource static void database(DynamicPropertyRegistry registry){registry.add("spring.datasource.url",postgres::getJdbcUrl);registry.add("spring.datasource.username",postgres::getUsername);registry.add("spring.datasource.password",postgres::getPassword);registry.add("spring.jpa.hibernate.ddl-auto",()->"validate");registry.add("spring.flyway.enabled",()->"true");registry.add("nwtrack.outbox.enabled",()->"false");}
    @Autowired OperationsController operationsController; @Autowired JdbcTemplate jdbc; @Autowired ProductionService production; @Autowired OperationsService operations; @Autowired PlacementService placements; @Autowired QcService qc; @Autowired NfcAssetService nfc; @Autowired ProcessMachineService machines; @Autowired StyleRevisionService revisions;
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired NotificationService notifications;
    @Autowired LotTrolleyService trolleyMappings;
    @Autowired PasswordEncoder passwords;
    @Autowired StorageUnitService storageUnits;
    @Autowired JwtEncoder tokenEncoder;
    @Autowired JwtDecoder tokenDecoder;
    private record Reply(int status,JsonNode body){}
    @Test void givenACredentialVersionedPinSessionWhenReadingProfileThenNoPolicyMigrationIsRequired() throws Exception {
        String current=login("admin","PC");
        var decoded=tokenDecoder.decode(current);
        assertThat(decoded.getClaims()).containsKey("credentialVersion").doesNotContainKey("credentialPolicyVersion");
        var claims=JwtClaimsSet.builder().claims(values->values.putAll(decoded.getClaims())).build();
        String legacy=tokenEncoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(),claims)).getTokenValue();
        Reply me=call("GET","/api/v1/auth/me",null,legacy);
        assertThat(me.status()).as(me.body().toString()).isEqualTo(200);
        assertThat(me.body().path("must_change_password").asBoolean()).isFalse();
        assertThat(call("POST","/api/v1/auth/refresh-tokens",null,legacy).status()).isEqualTo(200);
    }
    @Test void givenNoSessionWhenDiscoveringCredentialPolicyThenOnlyDefaultPinRulesAreReturned() throws Exception {
        Reply policy=call("GET","/api/v1/auth/credential-policy",null,null);
        assertThat(policy.status()).as(policy.body().toString()).isEqualTo(200);
        assertThat(policy.body().path("mode").asText()).isEqualTo("PIN");
        assertThat(policy.body().path("minLength").asInt()).isEqualTo(4);
        assertThat(policy.body().path("maxLength").asInt()).isEqualTo(4);
        assertThat(policy.body().path("digitsOnly").asBoolean()).isTrue();
        assertThat(policy.body().has("username")).isFalse();
        assertThat(policy.body().has("accessToken")).isFalse();
        assertThat(policy.body().has("bootstrapAdminPassword")).isFalse();
        JsonNode spec=call("GET","/v3/api-docs",null,null).body();
        JsonNode operation=spec.path("paths").path("/api/v1/auth/credential-policy").path("get");
        assertThat(operation.path("security").isArray()).isTrue();
        assertThat(operation.path("security").size()).isZero();
        assertThat(spec.path("components").path("schemas").path("CredentialPolicy").path("properties").has("mode")).isTrue();
        assertThat(spec.path("components").path("schemas").path("View").path("properties").has("processId")).isTrue();
    }

    @Test void givenPinFactoryWhenSigningInAndChangingCredentialsThenTextPasswordsAreRejected() throws Exception {
        String admin=login("admin","PC"),name="pin-factory-"+UUID.randomUUID();
        Reply created=call("POST","/api/v1/users",Map.of("username",name,"displayName","PIN user","initialPassword","0123","role","PRODUCTION_MANAGER"),admin);
        assertThat(created.status()).isEqualTo(200);
        assertThat(created.body().has("credential_upgrade_required")).isFalse();
        assertThat(call("POST","/api/v1/auth/login",Map.of("username",name,"password"," a text password ","clientType","PC"),null).status()).isEqualTo(400);
        Reply initial=call("POST","/api/v1/auth/login",Map.of("username",name,"password","0123","clientType","PC"),null);
        assertThat(initial.status()).as(initial.body().toString()).isEqualTo(200);
        String limited=initial.body().path("accessToken").asText();
        JsonNode profile=call("GET","/api/v1/auth/me",null,limited).body();
        assertThat(profile.path("must_change_password").asBoolean()).isTrue();
        assertThat(profile.has("credential_upgrade_required")).isFalse();
        assertThat(call("GET","/api/v1/trolleys",null,limited).status()).isEqualTo(403);
        assertThat(call("POST","/api/v1/auth/refresh-tokens",null,limited).status()).isEqualTo(403);
        assertThat(call("POST","/api/v1/auth/change-password",Map.of("currentPassword"," a text password ","newPassword","0482"),limited).status()).isEqualTo(400);
        assertThat(call("POST","/api/v1/auth/change-password",Map.of("currentPassword","0123","newPassword"," a text password "),limited).status()).isEqualTo(400);
        Reply changed=call("POST","/api/v1/auth/change-password",Map.of("currentPassword","0123","newPassword","0482"),limited);
        assertThat(changed.status()).as(changed.body().toString()).isEqualTo(200);
        String replacement=changed.body().path("authentication").path("accessToken").asText();
        assertThat(call("GET","/api/v1/auth/me",null,limited).status()).isEqualTo(401);
        assertThat(call("GET","/api/v1/auth/me",null,replacement).body().path("must_change_password").asBoolean()).isFalse();
        assertThat(call("POST","/api/v1/auth/login",Map.of("username",name,"password","0482","clientType","PC"),null).status()).isEqualTo(200);
        assertThat(call("POST","/api/v1/auth/refresh-tokens",null,replacement).status()).isEqualTo(200);
    }
    private record BinaryReply(int status,HttpHeaders headers,byte[] body){}
    private Reply call(String method,String path,Object body,String token)throws Exception{
        var builder=HttpRequest.newBuilder(URI.create("http://localhost:"+port+path)).header("Content-Type","application/json");
        if(token!=null)builder.header("Authorization","Bearer "+token);
        builder.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        var reply=HttpClient.newHttpClient().send(builder.build(),HttpResponse.BodyHandlers.ofString());
        return new Reply(reply.statusCode(),reply.body().isBlank()?json.nullNode():json.readTree(reply.body()));
    }
    private Reply uploadFile(String path,String filename,byte[] content,String token)throws Exception{
        String boundary="----nwtrack-"+UUID.randomUUID();
        ByteArrayOutputStream body=new ByteArrayOutputStream();
        body.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\""+filename+"\"\r\nContent-Type: application/pdf\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(content);
        body.write(("\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.UTF_8));
        var builder=HttpRequest.newBuilder(URI.create("http://localhost:"+port+path))
            .header("Content-Type","multipart/form-data; boundary="+boundary);
        if(token!=null)builder.header("Authorization","Bearer "+token);
        var reply=HttpClient.newHttpClient().send(builder.POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build(),HttpResponse.BodyHandlers.ofString());
        return new Reply(reply.statusCode(),reply.body().isBlank()?json.nullNode():json.readTree(reply.body()));
    }
    private String login(String user,String channel)throws Exception{
        String hash=jdbc.queryForObject("select password_hash from users where username=?",String.class,user);
        String password=passwords.matches("1234",hash)?"1234":"5678";
        Reply result=call("POST","/api/v1/auth/login",Map.of("username",user,"password",password,"clientType",channel),null);
        assertThat(result.status()).as(result.body().toString()).isEqualTo(200);String token=result.body().get("accessToken").asText();
        if(jdbc.queryForObject("select must_change_password from users where username=?",Boolean.class,user)) { Reply changed=call("POST","/api/v1/auth/change-password",Map.of("currentPassword",password,"newPassword","5678"),token); assertThat(changed.status()).as(changed.body().toString()).isEqualTo(200); token=changed.body().path("authentication").path("accessToken").asText(); }
        return token;
    }
    private BinaryReply download(String path,Object body,String token)throws Exception{
        var request=HttpRequest.newBuilder(URI.create("http://localhost:"+port+path))
            .header("Authorization","Bearer "+token).header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        var reply=HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofByteArray());
        return new BinaryReply(reply.statusCode(),reply.headers(),reply.body());
    }

    private record BackendFixture(UUID actor, UUID station, UUID process, UUID secondProcess,
                                  UUID style, UUID lot, UUID visit, UUID execution, UUID trolley, String tag) {}

    @Test void givenStationLotsWhenReadingDisplayThenQueuesAndQuantitiesFollowStationWork() throws Exception {
        String admin = login("admin", "PC");
        BackendFixture f = givenDispatchedLot("PROCESS");
        String base = "/api/v1/displays/stations/" + f.station();
        String filter = "&styleId=" + f.style();
        Reply incomingReply = call("GET", base + "/lots?queue=INCOMING&size=1" + filter, null, admin);
        assertThat(incomingReply.status()).as(incomingReply.body().toString()).isEqualTo(200);
        JsonNode incoming = incomingReply.body();
        assertThat(incoming.path("totalElements").asInt()).isEqualTo(1);
        assertThat(incoming.path("items").get(0).path("lotId").asText()).isEqualTo(f.lot().toString());
        assertThat(call("GET", base + "/lots?queue=CURRENT" + filter, null, admin).body().path("totalElements").asInt()).isZero();
        placements.receiveAndPlace(f.visit(), f.actor(), new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA, f.execution(), null));
        assertThat(call("GET", base + "/lots?queue=INCOMING" + filter, null, admin).body().path("totalElements").asInt()).isZero();
        assertThat(call("GET", base + "/lots?queue=CURRENT" + filter, null, admin).body().path("totalElements").asInt()).isEqualTo(1);
        UUID cancelled = production.createLot(f.style(), 30, f.actor());
        jdbc.update("update lots set status='CANCELLED' where id=?", cancelled);
        production.createLot(f.style(), null, f.actor());
        Reply overview = call("GET", base + "/overview?styleId=" + f.style(), null, admin);
        assertThat(overview.status()).as(overview.body().toString()).isEqualTo(200);
        assertThat(overview.body().path("summary").path("targetQuantity").asLong()).isEqualTo(10);
        assertThat(overview.body().path("summary").path("pendingQuantity").asLong()).isEqualTo(10);
        assertThat(overview.body().path("summary").path("unknownQuantityLotCount").asInt()).isEqualTo(1);
        jdbc.update("update process_executions set status='COMPLETED',started_at=now()-interval '5 minutes',completed_at=now() where station_visit_id=?", f.visit());
        jdbc.update("update lots set status='READY_FOR_DISPATCH' where id=?", f.lot());
        jdbc.update("update station_visits set status='READY_FOR_DISPATCH' where id=?", f.visit());
        JsonNode completed = call("GET", base + "/overview?styleId=" + f.style(), null, admin).body();
        assertThat(completed.path("summary").path("completedQuantity").asLong()).isEqualTo(10);
        assertThat(completed.path("summary").path("pendingQuantity").asLong()).isZero();
        assertThat(completed.path("queues").path("readyToDispatch").path("totalElements").asInt()).isEqualTo(1);
        jdbc.update("update process_executions set status='SKIPPED',reason='Operator skip' where id=?", f.execution());
        JsonNode skipped = call("GET", base + "/overview?styleId=" + f.style(), null, admin).body().path("summary");
        assertThat(skipped.path("completedQuantity").asLong()).isZero();
        assertThat(skipped.path("skippedQuantity").asLong()).isEqualTo(10);
        assertThat(skipped.path("pendingQuantity").asLong()).isZero();
        assertThat(call("GET", base + "/lots?queue=CURRENT&page=1&size=1" + filter, null, admin).body().path("items").size()).isZero();
        for (String invalid : List.of("queue=BAD", "queue=CURRENT&page=-1", "queue=CURRENT&size=101")) {
            assertThat(call("GET", base + "/lots?" + invalid, null, admin).status()).isEqualTo(400);
        }
    }

    @Test void givenCompletedStationWorkWhenDispatchedOnwardThenCreditRemainsAndOldQueueIsEmpty() throws Exception {
        String admin = login("admin", "PC");
        BackendFixture f = givenDispatchedLot("PROCESS");
        UUID nextStation = UUID.randomUUID(), nextProcess = UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)", nextStation, "NEXT-" + nextStation, "Next Station");
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,?,?)", nextProcess, "NEXT-P-" + nextProcess, "Next work", nextStation);
        UUID style = production.createConfiguredStyle("MULTI-" + UUID.randomUUID(), "Multiple Stations", f.actor(), List.of(f.process(), f.secondProcess(), nextProcess));
        production.release(style);
        UUID lot = production.createLot(style, 25, f.actor());
        UUID visit = jdbc.queryForObject("select id from station_visits where lot_id=? and station_id=?", UUID.class, lot, f.station());
        List<UUID> executions = jdbc.queryForList("select id from process_executions where station_visit_id=? order by sequence_no", UUID.class, visit);
        operations.linkTrolley(lot, givenTrolley(), f.actor());
        operations.dispatch(lot, f.actor());
        placements.receiveAndPlace(visit, f.actor(), new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA, executions.getFirst(), null));
        for (UUID execution : executions) {
            operations.transition(execution, "IN_PROGRESS", null, f.actor(), false);
            operations.transition(execution, "COMPLETED", null, f.actor(), false);
        }
        String path = "/api/v1/displays/stations/" + f.station() + "/overview?styleId=" + style;
        JsonNode ready = call("GET", path, null, admin).body();
        assertThat(ready.path("summary").path("completedQuantity").asLong()).isEqualTo(25);
        assertThat(ready.path("queues").path("readyToDispatch").path("items").get(0).path("nextStation").path("id").asText()).isEqualTo(nextStation.toString());
        operations.linkTrolley(lot, givenTrolley(), f.actor());
        operations.dispatch(lot, f.actor());
        JsonNode after = call("GET", path, null, admin).body();
        assertThat(after.path("summary").path("completedQuantity").asLong()).isEqualTo(25);
        assertThat(after.path("queues").path("readyToDispatch").path("totalElements").asInt()).isZero();
        JsonNode next = call("GET", "/api/v1/displays/stations/" + nextStation + "/lots?queue=INCOMING&styleId=" + style, null, admin).body();
        assertThat(next.path("totalElements").asInt()).isEqualTo(1);
        assertThat(next.path("items").get(0).path("previousStation").path("id").asText()).isEqualTo(f.station().toString());
        assertThat(call("GET", "/api/v1/displays/stations/" + f.station(), null, admin).status()).isEqualTo(200);
    }

    @Test void givenRouteRevisionsWhenReadingStationTotalsThenSupersededWorkDoesNotDuplicateOrBecomeSkipped() throws Exception {
        String admin = login("admin", "PC");
        BackendFixture f = givenDispatchedLot("PROCESS");
        placements.receiveAndPlace(f.visit(), f.actor(), new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA, f.execution(), null));
        operations.transition(f.execution(), "IN_PROGRESS", null, f.actor(), false);
        operations.transition(f.execution(), "COMPLETED", null, f.actor(), false);
        revisions.revise(f.style(), null, List.of(f.process(), f.secondProcess()), null,
                "Keep unfinished work", StyleRevisionService.Scope.ALL_IN_PROGRESS, f.actor(), "NW");
        Reply reply = call("GET", "/api/v1/displays/stations/" + f.station() + "/overview?styleId=" + f.style(), null, admin);
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);
        JsonNode summary = reply.body().path("summary");
        assertThat(summary.path("targetQuantity").asLong()).isEqualTo(10);
        assertThat(summary.path("pendingQuantity").asLong()).isEqualTo(10);
        assertThat(summary.path("skippedQuantity").asLong()).isZero();
        assertThat(reply.body().path("queues").path("current").path("totalElements").asInt()).isEqualTo(1);
        assertThat(reply.body().path("queues").path("current").path("items").get(0).path("process").path("processId").asText()).isEqualTo(f.secondProcess().toString());
    }

    @Test void givenManyDelayedLotsWhenPagingThenAlertsAreCappedAndAllCountsRemainUnpaged() throws Exception {
        String admin = login("admin", "PC");
        BackendFixture f = givenDispatchedLot("PROCESS");
        for (int i = 0; i < 11; i++) production.createLot(f.style(), 10, f.actor());
        jdbc.update("update station_visits set status='RECEIVED',received_at=now()-interval '2 hours' where lot_id in(select id from lots where style_id=?)", f.style());
        jdbc.update("update lots set status='IN_PROCESS',current_location_type='PROCESS_AREA',current_location_id=? where style_id=?", f.station(), f.style());
        jdbc.update("update process_executions set status='IN_PROGRESS',started_at=now()-interval '30 minutes',planned_duration_seconds=600 where sequence_no=1 and station_visit_id in(select sv.id from station_visits sv join lots l on l.id=sv.lot_id where l.style_id=?)", f.style());
        String base = "/api/v1/displays/stations/" + f.station();
        Reply overview = call("GET", base + "/overview?styleId=" + f.style(), null, admin);
        assertThat(overview.status()).as(overview.body().toString()).isEqualTo(200);
        assertThat(overview.body().path("summary").path("targetQuantity").asLong()).isEqualTo(120);
        assertThat(overview.body().path("summary").path("inProcessLotCount").asInt()).isEqualTo(12);
        assertThat(overview.body().path("alerts").path("delayedLotCount").asInt()).isEqualTo(12);
        assertThat(overview.body().path("alerts").path("delayedLots").size()).isEqualTo(10);
        assertThat(overview.body().path("alerts").path("truncated").asBoolean()).isTrue();
        assertThat(overview.body().path("queues").path("current").path("items").size()).isEqualTo(4);
        Set<String> ids = new HashSet<>();
        for (int page = 0; page < 3; page++) {
            JsonNode response = call("GET", base + "/lots?queue=CURRENT&delayed=true&size=4&page=" + page + "&styleId=" + f.style(), null, admin).body();
            assertThat(response.path("totalElements").asInt()).isEqualTo(12);
            for (JsonNode item : response.path("items")) assertThat(ids.add(item.path("lotId").asText())).isTrue();
        }
        assertThat(ids).hasSize(12);
        assertThat(call("GET", base + "/lots?queue=CURRENT&search=%25", null, admin).body().path("totalElements").asInt()).isZero();
        assertThat(call("GET", base + "/overview?styleId=" + UUID.randomUUID(), null, admin).status()).isEqualTo(404);
    }

    @Test void givenRestrictedReaderWhenReadingStationDisplayThenCardsTotalsAndAlertsRespectAccess() throws Exception {
        String admin = login("admin", "PC");
        BackendFixture own = givenDispatchedLot("PROCESS"), other = givenDispatchedLot("PROCESS");
        UUID user = givenAssignedRecipient(own, admin);
        String username = jdbc.queryForObject("select username from users where id=?", String.class, user);
        String reader = login(username, "PAD");
        String base = "/api/v1/displays/stations/";
        assertThat(call("GET", base + own.station() + "/overview", null, reader).status()).isEqualTo(200);
        assertThat(call("GET", base + other.station() + "/overview", null, reader).status()).isEqualTo(403);
        assertThat(call("GET", base + other.station() + "/lots?queue=INCOMING", null, reader).status()).isEqualTo(403);
        assertThat(call("GET", base + own.station() + "/overview?styleId=" + other.style(), null, reader).status()).isEqualTo(404);
        assertThat(call("GET", base + own.station() + "/overview", null, null).status()).isEqualTo(401);
    }

    @Test void givenStyleTargetsWhenMasterConfigurationChangesThenExecutionTargetsStayUnchanged() {
        BackendFixture f = givenDispatchedLot("PROCESS");
        assertThat(jdbc.queryForObject("select planned_duration_seconds from process_executions where id=?", Integer.class, f.execution())).isNull();
        jdbc.update("update style_processes set target_duration_seconds=900 where style_id=? and process_id=?", f.style(),f.process());
        UUID lot = production.createLot(f.style(), 10, f.actor());
        Integer target = jdbc.queryForObject("select pe.planned_duration_seconds from process_executions pe join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=? and pe.process_id=?", Integer.class, lot, f.process());
        assertThat(target).isEqualTo(900);
        jdbc.update("update processes set target_duration_seconds=1800 where id=?", f.process());
        assertThat(jdbc.queryForObject("select planned_duration_seconds from process_executions where id=?", Integer.class, f.execution())).isNull();
        assertThat(jdbc.queryForObject("select pe.planned_duration_seconds from process_executions pe join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=? and pe.process_id=?", Integer.class, lot, f.process())).isEqualTo(900);
    }

    @Test void givenPauseBlockAndResumeHistoryWhenShowingProgressThenOnlyRunningIntervalsAccumulate() throws Exception {
        String admin = login("admin", "PC");
        BackendFixture f = givenDispatchedLot("DEVICES");
        placements.receiveAndPlace(f.visit(), f.actor(), new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA, f.execution(), null));
        OffsetDateTime start = jdbc.queryForObject("select now()-interval '70 minutes'", OffsetDateTime.class);
        jdbc.update("update process_executions set status='IN_PROGRESS',started_at=?,planned_duration_seconds=1200 where id=?", start, f.execution());
        String[] states = {"PAUSED", "IN_PROGRESS", "BLOCKED", "PENDING", "IN_PROGRESS"};
        int[] minutes = {10, 30, 40, 60, 65};
        for (int i = 0; i < states.length; i++) {
            jdbc.update("insert into process_state_events(process_execution_id,to_status,occurred_at) values (?,?,?)", f.execution(), states[i], start.plusMinutes(minutes[i]));
        }
        UUID machine = UUID.randomUUID();
        jdbc.update("insert into machines(id,station_id,process_id,name,machine_type) values (?,?,?,'WASH-01','WASH')", machine, f.station(), f.process());
        jdbc.update("insert into process_machine_usage(process_execution_id,machine_id,started_by) values (?,?,?)", f.execution(), machine, f.actor());
        String base = "/api/v1/displays/stations/" + f.station();
        Reply reply = call("GET", base + "/lots?queue=CURRENT", null, admin);
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);
        JsonNode card = reply.body().path("items").get(0);
        assertThat(card.path("timing").path("activeElapsedSeconds").asLong()).isBetween(1498L, 1502L);
        assertThat(card.path("timing").path("delaySeconds").asLong()).isBetween(298L, 302L);
        assertThat(card.path("timing").path("elapsedPlannedPercent").decimalValue()).isBetween(new BigDecimal("124.8"), new BigDecimal("125.2"));
        assertThat(card.path("activeMachines").get(0).path("id").asText()).isEqualTo(machine.toString());
        jdbc.update("update process_executions set planned_duration_seconds=null where id=?", f.execution());
        JsonNode untargeted = call("GET", base + "/lots?queue=CURRENT", null, admin).body().path("items").get(0).path("timing");
        assertThat(untargeted.path("plannedDurationSeconds").isNull()).isTrue();
        assertThat(untargeted.path("delaySeconds").isNull()).isTrue();
        assertThat(call("GET", base + "/lots?queue=CURRENT&delayed=true", null, admin).body().path("totalElements").asInt()).isZero();
    }

    @Test void givenPausedAndStoredLotsWhenReadingDisplayThenTimingLocationAndAlertsAreTruthful() throws Exception {
        String admin = login("admin", "PC");
        BackendFixture f = givenDispatchedLot("PROCESS");
        jdbc.update("update process_executions set planned_duration_seconds=1200 where id=?", f.execution());
        placements.receiveAndPlace(f.visit(), f.actor(), new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA, f.execution(), null));
        jdbc.update("update process_executions set status='PAUSED',started_at=now()-interval '60 minutes' where id=?", f.execution());
        jdbc.update("insert into process_state_events(process_execution_id,from_status,to_status,occurred_at) values (?,'IN_PROGRESS','PAUSED',now()-interval '30 minutes')", f.execution());
        String base = "/api/v1/displays/stations/" + f.station();
        Reply display = call("GET", base + "/lots?queue=CURRENT&delayed=true", null, admin);
        assertThat(display.status()).as(display.body().toString()).isEqualTo(200);
        JsonNode card = display.body().path("items").get(0);
        assertThat(card.path("timing").path("activeElapsedSeconds").asLong()).isBetween(1798L, 1802L);
        assertThat(card.path("timing").path("delaySeconds").asLong()).isBetween(598L, 602L);
        assertThat(card.path("workStatus").asText()).isEqualTo("PAUSED");
        assertThat(card.path("etaAt").isNull()).isTrue();
        JsonNode overview = call("GET", base + "/overview", null, admin).body();
        assertThat(overview.path("alerts").path("delayedLotCount").asInt()).isEqualTo(1);
        assertThat(overview.path("alerts").path("delayedLots").get(0).path("lotId").asText()).isEqualTo(f.lot().toString());
        UUID unit = UUID.randomUUID();
        jdbc.update("insert into storage_locations(id,code,name,active) values (?,?,?,false)", unit, "SU-" + unit, "Test storage");
        jdbc.update("update lots set status='IN_STORAGE',current_location_type='STORAGE',current_location_id=? where id=?", unit, f.lot());
        JsonNode stored = call("GET", base + "/lots?queue=CURRENT", null, admin).body().path("items").get(0);
        assertThat(stored.path("workStatus").asText()).isEqualTo("STORED");
        assertThat(stored.path("location").path("code").asText()).isEqualTo("SU-" + unit);
        assertThat(stored.path("location").path("type").asText()).isEqualTo("STORAGE");
        jdbc.update("update process_executions set status='COMPLETED',completed_at=now() where station_visit_id=?", f.visit());
        JsonNode readyStored = call("GET", base + "/lots?queue=READY_TO_DISPATCH", null, admin).body().path("items").get(0);
        assertThat(readyStored.path("workStatus").asText()).isEqualTo("STORED");
        assertThat(readyStored.path("stationOutcome").asText()).isEqualTo("COMPLETED");
    }

    private UUID givenStationZero() {
        var existing=jdbc.queryForList("select id from stations where is_station_zero",UUID.class);
        if(!existing.isEmpty())return existing.getFirst();
        return jdbc.queryForObject("insert into stations(code,name,is_station_zero) values ('S0','Station 0',true) returning id",UUID.class);
    }
    private ApiPage<Map<String,Object>> incomingAsAdmin(UUID station)throws Exception{
        var context=SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new JwtAuthenticationToken(tokenDecoder.decode(login("admin","PC"))));
        SecurityContextHolder.setContext(context);
        try{return operationsController.incoming(station);}finally{SecurityContextHolder.clearContext();}
    }

    private BackendFixture givenDispatchedLot(String mode) {
        String suffix = UUID.randomUUID().toString();
        UUID actor = jdbc.queryForObject("select id from users where username='admin'", UUID.class);
        UUID station = UUID.randomUUID(), process = UUID.randomUUID(), second = UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)", station, "BDD-" + suffix, "BDD station");
        jdbc.update("insert into processes(id,code,name,station_id,nfc_mode) values (?,?,?,?,?),(?,?,?,?,?)",
                process, "BDD-P-" + suffix, "First work", station, mode,
                second, "BDD-P2-" + suffix, "Second work", station, "PROCESS");
        UUID style = production.createConfiguredStyle("BDD-" + suffix, "Behavior scenarios", actor, List.of(process, second));
        production.release(style);
        UUID lot = production.createLot(style, 10, actor);
        UUID visit = jdbc.queryForObject("select id from station_visits where lot_id=?", UUID.class, lot);
        UUID execution = jdbc.queryForObject("select id from process_executions where station_visit_id=? and sequence_no=1", UUID.class, visit);
        UUID trolley = givenTrolley();
        operations.linkTrolley(lot, trolley, actor);
        operations.dispatch(lot, actor);
        String tag = "BDD-TAG-" + suffix;
        if ("PROCESS".equals(mode)) nfc.registerAndAssign(tag, "PROCESS", process, actor, "BDD");
        return new BackendFixture(actor, station, process, second, style, lot, visit, execution, trolley, tag);
    }

    private UUID givenTrolley() {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into trolleys(id,code) values (?,?)", id, "BDD-T-" + id);
        return id;
    }

    private void givenNotification(BackendFixture f, UUID recipient) {
        jdbc.update("insert into notifications(id,recipient_user_id,event_type,payload) values (?,?,'INCOMING_LOT',?::jsonb)",
                UUID.randomUUID(), recipient, "{\"lotId\":\"" + f.lot() + "\",\"lotStatus\":\"OLD\"}");
    }

    @Test void draftStyleWithoutLotsReturnsZeroTotalQuantity() throws Exception {
        String admin = login("admin", "PC");
        UUID actor = jdbc.queryForObject("select id from users where username='admin'", UUID.class);
        UUID style = production.createStyle("DRAFT-" + UUID.randomUUID(), null, actor);
        Reply response = call("GET", "/api/v1/styles/" + style, null, admin);
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body().path("status").asText()).isEqualTo("DRAFT");
        assertThat(response.body().path("total_quantity").asInt()).isZero();
    }

    @Test void styleAttachmentsAreValidatedStoredAndDownloaded() throws Exception {
        String admin=login("admin","PC");
        UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class);
        UUID style=production.createStyle("FILE-"+UUID.randomUUID(),null,actor);
        byte[] pdf="%PDF-1.7\nUI integration test".getBytes(StandardCharsets.US_ASCII);
        Path directory=Path.of("./style-files").toAbsolutePath().normalize();
        try {
            Reply uploaded=uploadFile("/api/v1/styles/"+style+"/files","spec.pdf",pdf,admin);
            assertThat(uploaded.status()).isEqualTo(200);
            String fileId=uploaded.body().path("id").asText();
            assertThat(uploaded.body().path("file_size").asInt()).isEqualTo(pdf.length);
            Reply rejected=uploadFile("/api/v1/styles/"+style+"/files","spec.txt",pdf,admin);
            assertThat(rejected.status()).isEqualTo(400);
            byte[] oversized=new byte[5*1024*1024+1];
            byte[] signature="%PDF-1.7".getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(signature,0,oversized,0,signature.length);
            assertThat(uploadFile("/api/v1/styles/"+style+"/files","large.pdf",oversized,admin).status()).isEqualTo(413);

            Reply listed=call("GET","/api/v1/styles/"+style+"/files",null,admin);
            assertThat(listed.status()).isEqualTo(200);
            assertThat(listed.body().size()).isEqualTo(1);
            var response=HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://localhost:"+port+"/api/v1/styles/"+style+"/files/"+fileId))
                    .header("Authorization","Bearer "+admin).GET().build(),HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(pdf);
            assertThat(response.headers().firstValue("Content-Disposition").orElse("")).contains("spec.pdf");
        } finally {
            List<String> keys=jdbc.queryForList("select storage_key from style_files where style_id=?",String.class,style);
            jdbc.update("delete from style_files where style_id=?",style);
            for(String key:keys)Files.deleteIfExists(directory.resolve(key));
            Files.deleteIfExists(directory);
        }
    }

    @Test void receivingAtProcessAreaWaitsUntilProcessStartsAndReportsDurations() throws Exception {
        String admin = login("admin", "PC");
        BackendFixture f = givenDispatchedLot("PROCESS");
        placements.receiveAndPlace(f.visit(), f.actor(),
                new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA, f.execution(), null));
        assertThat(jdbc.queryForObject("select status from lots where id=?", String.class, f.lot())).isEqualTo("WAITING");
        assertThat(call("GET", "/api/v1/lots/" + f.lot(), null, admin).body().path("status").asText()).isEqualTo("WAITING");
        Reply waitingLots=call("GET","/api/v1/lots?status=WAITING&size=100",null,admin);
        assertThat(waitingLots.body().path("items").findValuesAsText("id")).contains(f.lot().toString());
        Reply dashboard=call("GET","/api/v1/dashboard",null,admin);
        assertThat(dashboard.body().path("metrics").path("waitingLots").asInt()).isGreaterThanOrEqualTo(1);
        jdbc.update("update lots set created_at=now()-interval '30 seconds',waiting_started_at=now()-interval '12 seconds' where id=?", f.lot());

        machines.transition(f.execution(), "start", null, f.tag(), List.of(), f.actor());

        var lot = jdbc.queryForMap("select status,waiting_started_at,waiting_duration_seconds from lots where id=?", f.lot());
        assertThat(lot.get("status")).isEqualTo("IN_PROCESS");
        assertThat(lot.get("waiting_started_at")).isNull();
        assertThat(((Number) lot.get("waiting_duration_seconds")).longValue()).isGreaterThanOrEqualTo(12);
        var detail = call("GET", "/api/v1/lots/" + f.lot(), null, admin).body();
        assertThat(detail.path("total_duration_seconds").asLong()).isGreaterThanOrEqualTo(30);
        assertThat(detail.path("waiting_duration_seconds").asLong()).isGreaterThanOrEqualTo(12);
        Reply history = call("GET", "/api/v1/stations/" + f.station() + "/history?size=100", null, admin);
        assertThat(history.status()).isEqualTo(200);
        assertThat(history.body().path("items").findValuesAsText("lot_id")).contains(f.lot().toString());
        assertThat(history.body().path("items").get(0).path("processes").isArray()).as(history.body().toString()).isTrue();
    }

    @Test void routeRevisionKeepsOrClosesWaitingPeriodAccordingToNextStation() {
        BackendFixture f=givenDispatchedLot("PROCESS");
        placements.receiveAndPlace(f.visit(),f.actor(),
                new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,f.execution(),null));
        OffsetDateTime waitingSince=jdbc.queryForObject("select waiting_started_at from lots where id=?",OffsetDateTime.class,f.lot());

        revisions.revise(f.style(),null,List.of(f.secondProcess()),null,"Keep work at this station",
                StyleRevisionService.Scope.ALL_IN_PROGRESS,f.actor(),"NW");
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,f.lot())).isEqualTo("WAITING");
        assertThat(jdbc.queryForObject("select waiting_started_at from lots where id=?",OffsetDateTime.class,f.lot())).isEqualTo(waitingSince);

        UUID nextStation=UUID.randomUUID(),nextProcess=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)",nextStation,"REV-S-"+nextStation,"Revised station");
        jdbc.update("insert into processes(id,code,name,station_id,nfc_mode) values (?,?,?,?,'PROCESS')",
                nextProcess,"REV-P-"+nextProcess,"Revised process",nextStation);
        revisions.revise(f.style(),null,List.of(nextProcess),null,"Move work to another station",
                StyleRevisionService.Scope.ALL_IN_PROGRESS,f.actor(),"NW");
        var lot=jdbc.queryForMap("select status,waiting_started_at,waiting_duration_seconds from lots where id=?",f.lot());
        assertThat(lot.get("status")).isEqualTo("READY_FOR_DISPATCH");
        assertThat(lot.get("waiting_started_at")).isNull();
        assertThat(((Number)lot.get("waiting_duration_seconds")).longValue()).isGreaterThanOrEqualTo(0);
    }

    @Test void givenLotsWithDifferentStatusesWhenFilteringThenCountsSearchAndPaginationUseExactCurrentStatus() throws Exception {
        String admin = login("admin", "PC");
        BackendFixture f = givenDispatchedLot("PROCESS");
        UUID ready = production.createLot(f.style(), null, f.actor());
        String path = "/api/v1/styles/" + f.style() + "/lots";
        Reply filtered = call("GET", path + "?status=READY&size=1", null, admin);
        assertThat(filtered.status()).isEqualTo(200);
        assertThat(filtered.body().path("totalElements").asInt()).isEqualTo(1);
        assertThat(filtered.body().path("items").get(0).path("id").asText()).isEqualTo(ready.toString());
        Reply combined = call("GET", path + "?status=READY,DISPATCHED&status=READY&size=1&page=1", null, admin);
        assertThat(combined.body().path("totalElements").asInt()).isEqualTo(2);
        assertThat(combined.body().path("items").size()).isEqualTo(1);
        assertThat(call("GET", path + "?status=READY&search=DISPATCHED", null, admin).body().path("totalElements").asInt()).isZero();
        for (String endpoint : List.of(path, "/api/v1/lots", "/api/v1/notifications")) {
            for (String status : List.of("ready", "READY,invalid", "READY,", "")) {
                Reply invalid = call("GET", endpoint + "?status=" + status, null, admin);
                assertThat(invalid.status()).as(endpoint + status).isEqualTo(400);
                assertThat(invalid.body().path("code").asText()).isEqualTo("INVALID_ARGUMENT");
            }
        }
        givenNotification(f, f.actor());
        jdbc.update("insert into notifications(id,recipient_user_id,event_type,payload) values (?,?,'OTHER','{}'::jsonb)", UUID.randomUUID(), f.actor());
        assertThat(call("GET", "/api/v1/notifications?status=DISPATCHED&search=" + f.lot(), null, admin).body().path("totalElements").asInt()).isEqualTo(1);
        jdbc.update("update lots set status='IN_STORAGE' where id=?", f.lot());
        assertThat(call("GET", "/api/v1/notifications?status=DISPATCHED&search=" + f.lot(), null, admin).body().path("totalElements").asInt()).isZero();
        assertThat(call("GET", "/api/v1/notifications?status=IN_STORAGE&search=" + f.lot(), null, admin).body().path("totalElements").asInt()).isEqualTo(1);
        String number = jdbc.queryForObject("select style_number from styles where id=?", String.class, f.style());
        Reply styles = call("GET", "/api/v1/styles?search=" + number, null, admin);
        assertThat(styles.body().path("items").get(0).path("total_quantity").asInt()).isEqualTo(10);
    }

    @Test void givenInitialHandoffWhenReplacingTrolleyThenVisitIsPreservedAndFailureRollsBack() throws Exception {
        BackendFixture f = givenDispatchedLot("PROCESS");
        UUID replacement = givenTrolley();
        var before = jdbc.queryForMap("select dispatched_at,version from station_visits where id=?", f.visit());
        trolleyMappings.assign(f.lot(), replacement, f.actor(), true);
        assertThat(jdbc.queryForObject("select trolley_id from lot_trolley_assignments where lot_id=? and released_at is null", UUID.class, f.lot())).isEqualTo(replacement);
        assertThat(jdbc.queryForObject("select status from trolleys where id=?", String.class, f.trolley())).isEqualTo("AVAILABLE");
        assertThat(jdbc.queryForMap("select dispatched_at,version from station_visits where id=?", f.visit())).isEqualTo(before);
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id=? and event_type='INCOMING_LOT'", Integer.class, f.lot())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from audit_log where object_id=? and action='TROLLEY_REASSIGNED'", Integer.class, f.lot())).isEqualTo(1);
        trolleyMappings.assign(f.lot(), replacement, f.actor(), true);
        assertThat(jdbc.queryForObject("select count(*) from audit_log where object_id=? and action='TROLLEY_REASSIGNED'", Integer.class, f.lot())).isEqualTo(1);
        UUID inactive = givenTrolley();
        jdbc.update("update trolleys set active=false where id=?", inactive);
        assertThatThrownBy(() -> trolleyMappings.assign(f.lot(), inactive, f.actor(), true)).isInstanceOf(BusinessRuleException.class);
        BackendFixture occupied = givenDispatchedLot("PROCESS");
        assertThatThrownBy(() -> trolleyMappings.assign(f.lot(), occupied.trolley(), f.actor(), true)).isInstanceOf(BusinessRuleException.class);
        assertThat(jdbc.queryForObject("select trolley_id from lot_trolley_assignments where lot_id=? and released_at is null", UUID.class, f.lot())).isEqualTo(replacement);
        assertThatThrownBy(() -> trolleyMappings.unassign(f.lot(), f.actor())).isInstanceOf(BusinessRuleException.class);
        placements.receiveAndPlace(f.visit(), f.actor(), new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA, f.execution(), null));
        assertThat(jdbc.queryForObject("select status from trolleys where id=?", String.class, replacement)).isEqualTo("AVAILABLE");
        assertThatThrownBy(() -> trolleyMappings.assign(f.lot(), f.trolley(), f.actor(), true)).isInstanceOf(BusinessRuleException.class);
    }

    @Test void givenEmptyUnitWhenTwoLotsArePlacedConcurrentlyThenExactlyOneWins() throws Exception {
        login("admin", "PC");
        BackendFixture first=givenDispatchedLot("PROCESS"), second=givenDispatchedLot("PROCESS");
        UUID unit=givenStorageUnit(first.actor());
        CountDownLatch ready=new CountDownLatch(2), start=new CountDownLatch(1);
        try (var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var futures=List.of(first,second).stream().map(f -> executor.submit(() -> {
                ready.countDown();
                if(!start.await(10,TimeUnit.SECONDS))throw new IllegalStateException("Placement start timed out");
                try {
                    placements.receiveAndPlace(f.visit(),f.actor(),new PlacementService.PlacementCommand(
                            PlacementService.DestinationType.STORAGE,null,unit));
                    return "PLACED";
                } catch(BusinessRuleException ex) { return ex.code(); }
            })).toList();
            assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();start.countDown();
            assertThat(List.of(futures.get(0).get(20,TimeUnit.SECONDS),futures.get(1).get(20,TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("PLACED","STORAGE_UNIT_OCCUPIED");
        }
        assertThat(jdbc.queryForObject("select count(*) from storage_occupancies where storage_location_id=? and retrieved_at is null",Integer.class,unit)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from lot_trolley_assignments where lot_id in (?,?) and released_at is null",Integer.class,first.lot(),second.lot())).isEqualTo(1);
    }

    @Test void givenOccupiedUnitWhenRetrievedThenItCanReceiveALotFromAnotherStation() throws Exception {
        String admin=login("admin","PC");
        BackendFixture first=givenDispatchedLot("PROCESS"), second=givenDispatchedLot("PROCESS");
        UUID unit=givenStorageUnit(first.actor());
        placements.receiveAndPlace(first.visit(),first.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.STORAGE,null,unit));
        assertThatThrownBy(() -> storageUnits.status(unit,false)).isInstanceOf(BusinessRuleException.class);
        assertThat(call("POST","/api/v1/storage-units/"+unit+"/retrieve",Map.of("lotId",first.lot(),"trolleyId",second.trolley()),admin).status()).isEqualTo(409);
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,first.lot())).isEqualTo("IN_STORAGE");
        UUID tag=jdbc.queryForObject("select id from nfc_tags where storage_location_id=? and active",UUID.class,unit);
        assertThatThrownBy(() -> nfc.unassign(tag,first.actor(),"Cannot detach occupied unit")).isInstanceOf(BusinessRuleException.class);
        operations.retrieveStorage(unit,first.lot(),givenTrolley(),first.actor());
        placements.receiveAndPlace(second.visit(),second.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.STORAGE,null,unit));
        assertThat(jdbc.queryForObject("select lot_id from storage_occupancies where storage_location_id=? and retrieved_at is null",UUID.class,unit)).isEqualTo(second.lot());
        assertThat(jdbc.queryForMap("select current_location_type,current_location_id from lots where id=?",second.lot()))
                .containsEntry("current_location_type","STORAGE").containsEntry("current_location_id",unit);
        assertThat(jdbc.queryForObject("select station_id from storage_occupancies where lot_id=?",UUID.class,first.lot())).isEqualTo(first.station());
    }

    @Test void givenStandaloneUnitWhenConfiguredThenExactlyOneRegisteredTagIsRequired() throws Exception {
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString();
        assertThat(call("POST","/api/v1/storage-units",Map.of("code","UNIT-"+suffix,"name","Rack"),admin).status()).isEqualTo(400);
        Reply tag=call("POST","/api/v1/nfc-tags",Map.of("uid","UNIT-TAG-"+suffix,"name","Unit tag "+suffix),admin);
        Reply created=call("POST","/api/v1/storage-units",Map.of("code","UNIT-"+suffix,"name","Rack","tagId",tag.body().get("id").asText()),admin);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        assertThat(created.body().has("station_id")).isFalse();
        assertThat(created.body().has("storage_area_id")).isFalse();
        assertThat(created.body().get("occupied").asBoolean()).isFalse();
        String id=created.body().get("id").asText();
        Reply scan=call("POST","/api/v1/nfc/resolve",Map.of("uid","UNIT-TAG-"+suffix),admin);
        assertThat(scan.status()).isEqualTo(200);
        assertThat(scan.body().path("stationId").isNull()).isTrue();
        assertThat(scan.body().path("processAssignments").isEmpty()).isTrue();
        assertThat(call("DELETE","/api/v1/nfc-assignments/"+tag.body().get("id").asText(),Map.of("reason","Try detaching"),admin).status()).isEqualTo(409);
        assertThat(call("POST","/api/v1/storage-units",Map.of("code","unit-"+suffix,"name","Duplicate","tagId",tag.body().get("id").asText()),admin).status()).isEqualTo(409);
        assertThat(call("DELETE","/api/v1/storage-units/"+id,null,admin).status()).isEqualTo(200);
        assertThat(call("PATCH","/api/v1/storage-units/"+id+"/status",Map.of("active",true),admin).status()).isEqualTo(200);
    }

    private UUID givenStorageUnit(UUID actor) {
        UUID id=UUID.randomUUID();
        jdbc.update("insert into storage_locations(id,code,name,active) values (?,?,?,false)",id,"BDD-U-"+id,"Rack 1");
        nfc.registerAndAssign("BDD-TAG-"+id,"STORAGE_UNIT",id,actor,"BDD unit");
        jdbc.update("update storage_locations set active=true where id=?",id);
        return id;
    }

    @Test void givenUnitTagWhenReplacementFailsThenOriginalAssignmentAndHistoryRemain() throws Exception {
        String admin=login("admin","PC");
        BackendFixture f=givenDispatchedLot("PROCESS");
        UUID unit=givenStorageUnit(f.actor()),other=givenStorageUnit(f.actor());
        UUID original=jdbc.queryForObject("select id from nfc_tags where storage_location_id=? and active",UUID.class,unit);
        UUID unavailable=jdbc.queryForObject("select id from nfc_tags where storage_location_id=? and active",UUID.class,other);
        var failed=call("PUT","/api/v1/storage-units/"+unit,Map.of("code","REPLACED-"+unit,"name","Rack","tagId",unavailable),admin);
        assertThat(failed.status()).isEqualTo(409);
        assertThat(jdbc.queryForObject("select id from nfc_tags where storage_location_id=? and active",UUID.class,unit)).isEqualTo(original);
        assertThat(jdbc.queryForObject("select count(*) from nfc_assignment_history where nfc_tag_id=? and unassigned_at is null",Integer.class,original)).isEqualTo(1);
        String uid="REPLACE-"+UUID.randomUUID();
        Reply fresh=call("POST","/api/v1/nfc-tags",Map.of("uid",uid,"name",uid),admin);
        Reply saved=call("PUT","/api/v1/storage-units/"+unit,Map.of("code","REPLACED-"+unit,"name","Rack","tagId",fresh.body().get("id").asText()),admin);
        assertThat(saved.status()).as(saved.body().toString()).isEqualTo(200);
        assertThat(saved.body().get("active").asBoolean()).isTrue();
        assertThat(jdbc.queryForObject("select active from nfc_tags where id=?",Boolean.class,original)).isFalse();
    }

    @Test void givenRestrictedOperatorWhenScanningSharedUnitThenOtherLotsStayPrivate() throws Exception {
        String admin=login("admin","PC");
        BackendFixture allowed=givenDispatchedLot("PROCESS"),restricted=givenDispatchedLot("PROCESS");
        UUID recipient=givenAssignedRecipient(allowed,admin);
        String username=jdbc.queryForObject("select username from users where id=?",String.class,recipient);
        String operator=login(username,"PAD");
        UUID unit=givenStorageUnit(allowed.actor());
        placements.receiveAndPlace(restricted.visit(),restricted.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.STORAGE,null,unit));
        Reply scan=call("POST","/api/v1/nfc/resolve",Map.of("uid","BDD-TAG-"+unit),operator);
        assertThat(scan.status()).isEqualTo(200);
        assertThat(scan.body().path("lot_id").isNull()).isTrue();
        assertThat(call("GET","/api/v1/storage-units/"+unit+"/occupancies",null,operator).body().path("totalElements").asInt()).isZero();
        assertThat(call("POST","/api/v1/storage-units/"+unit+"/retrieve",Map.of("lotId",restricted.lot(),"trolleyId",givenTrolley()),operator).status()).isEqualTo(403);
        assertThat(jdbc.queryForObject("select lot_id from storage_occupancies where storage_location_id=? and retrieved_at is null",UUID.class,unit)).isEqualTo(restricted.lot());
    }

    @Test void givenStoredWorkWhenStartingThenRetrievalIsRequiredAndSuccessfulStartReleasesTrolley() throws Exception {
        String admin = login("admin", "PC");
        BackendFixture f = givenDispatchedLot("PROCESS");
        UUID area = UUID.randomUUID(), unit = UUID.randomUUID();
        unit=givenStorageUnit(f.actor());
        placements.receiveAndPlace(f.visit(), f.actor(), new PlacementService.PlacementCommand(PlacementService.DestinationType.STORAGE, null, unit));
        Reply blocked = call("POST", "/api/v1/process-executions/" + f.execution() + "/start", Map.of("processNfcUid", f.tag()), admin);
        assertThat(blocked.status()).isEqualTo(409);
        assertThat(blocked.body().path("code").asText()).isEqualTo("STORAGE_RETRIEVAL_REQUIRED");
        assertThat(jdbc.queryForObject("select status from process_executions where id=?", String.class, f.execution())).isEqualTo("PENDING");
        UUID trolley = givenTrolley();
        operations.retrieveStorage(unit, f.lot(), trolley, f.actor());
        assertThatThrownBy(() -> machines.transition(f.execution(), "start", null, "WRONG", List.of(), f.actor())).isInstanceOf(BusinessRuleException.class);
        assertThat(jdbc.queryForObject("select current_location_type from lots where id=?", String.class, f.lot())).isEqualTo("TROLLEY");
        jdbc.update("update trolleys set active=false where id=?", trolley);
        machines.transition(f.execution(), "start", null, f.tag(), List.of(), f.actor());
        var lot = jdbc.queryForMap("select status,current_location_type,current_location_id from lots where id=?", f.lot());
        assertThat(lot).containsEntry("status", "IN_PROCESS").containsEntry("current_location_type", "PROCESS_AREA").containsEntry("current_location_id", f.station());
        assertThat(jdbc.queryForObject("select count(*) from lot_trolley_assignments where lot_id=? and released_at is null", Integer.class, f.lot())).isZero();
        assertThat(jdbc.queryForObject("select status from trolleys where id=?", String.class, trolley)).isEqualTo("INACTIVE");
        int events = jdbc.queryForObject("select count(*) from lot_location_events where lot_id=? and location_type='PROCESS_AREA'", Integer.class, f.lot());
        machines.transition(f.execution(), "pause", "Break", null, List.of(), f.actor());
        machines.transition(f.execution(), "resume", null, null, List.of(), f.actor());
        assertThat(jdbc.queryForObject("select count(*) from lot_location_events where lot_id=? and location_type='PROCESS_AREA'", Integer.class, f.lot())).isEqualTo(events);
    }


    private UUID givenAssignedRecipient(BackendFixture f, String admin) throws Exception {
        String username = "bdd-user-" + UUID.randomUUID();
        Reply reply = call("POST", "/api/v1/users", Map.of("username", username, "displayName", username,
                "initialPassword", "1234", "role", "PROCESS_MANAGER"), admin);
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);
        UUID user = jdbc.queryForObject("select id from users where username=?", UUID.class, username);
        jdbc.update("insert into user_process_assignments(user_id,process_id,active_on_shift) values (?,?,true)", user, f.process());
        login(username, "PAD");
        return user;
    }

    @Test void givenActiveMachineWhenPausedReplacedAndCompletedThenLiveLocationTracksOnlyActiveUsage() {
        BackendFixture f = givenDispatchedLot("DEVICES");
        UUID first = UUID.randomUUID(), replacement = UUID.randomUUID();
        jdbc.update("insert into machines(id,station_id,process_id,name,machine_type) values (?,?,?,'First machine','WASH'),(?,?,?,'Replacement machine','WASH')",
                first, f.station(), f.process(), replacement, f.station(), f.process());
        String firstTag = "FIRST-" + first, replacementTag = "SECOND-" + replacement;
        nfc.registerAndAssign(firstTag, "MACHINE", first, f.actor(), "BDD");
        nfc.registerAndAssign(replacementTag, "MACHINE", replacement, f.actor(), "BDD");
        placements.receiveAndPlace(f.visit(), f.actor(), new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA, f.execution(), null));
        assertThat(notifications.currentPayload(Map.of("lotId", f.lot())).get("currentMachineId")).isNull();
        machines.transition(f.execution(), "start", null, null, List.of(firstTag), f.actor());
        assertThat(notifications.currentPayload(Map.of("lotId", f.lot())).get("currentMachineId")).isEqualTo(first.toString());
        machines.transition(f.execution(), "pause", "Break", null, List.of(), f.actor());
        assertThat(notifications.currentPayload(Map.of("lotId", f.lot()))).containsEntry("currentMachineName", "First machine");
        int before = jdbc.queryForObject("select count(*) from outbox_events where aggregate_id=? and event_type='LOT_UPDATED'", Integer.class, f.lot());
        machines.replaceMachine(f.execution(), firstTag, replacementTag, "Repair", f.actor());
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id=? and event_type='LOT_UPDATED'", Integer.class, f.lot())).isGreaterThan(before);
        assertThat(notifications.currentPayload(Map.of("lotId", f.lot()))).containsEntry("currentMachineName", "Replacement machine");
        machines.transition(f.execution(), "resume", null, null, List.of(), f.actor());
        machines.transition(f.execution(), "complete", null, null, List.of(), f.actor());
        var payload = notifications.currentPayload(Map.of("lotId", f.lot()));
        assertThat(payload.get("currentMachineId")).isNull();
        assertThat(payload.get("currentMachineName")).isNull();
        assertThat(json.valueToTree(payload).path("processExecutions").get(0).path("status").asText()).isEqualTo("COMPLETED");
    }

    @Test void givenConcurrentReplacementAndReceiptWhenBothRunThenReceiptReleasesTheCurrentAssignment() throws Exception {
        BackendFixture f = givenDispatchedLot("PROCESS");
        UUID replacement = givenTrolley();
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var replace = pool.submit(() -> {
                start.await();
                try {
                    trolleyMappings.assign(f.lot(), replacement, f.actor(), true);
                } catch (BusinessRuleException expectedReceiptWon) {
                    assertThat(expectedReceiptWon.code()).isIn("TROLLEY_REASSIGNMENT_NOT_ALLOWED", "TROLLEY_MAPPING_NOT_ALLOWED");
                }
                return true;
            });
            var receive = pool.submit(() -> {
                start.await();
                placements.receiveAndPlace(f.visit(), f.actor(), new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA, f.execution(), null));
                return true;
            });
            start.countDown();
            assertThat(replace.get(15, TimeUnit.SECONDS)).isTrue();
            assertThat(receive.get(15, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(jdbc.queryForObject("select count(*) from lot_trolley_assignments where lot_id=? and released_at is null", Integer.class, f.lot())).isZero();
        assertThat(jdbc.queryForObject("select status from trolleys where id=?", String.class, f.trolley())).isEqualTo("AVAILABLE");
        assertThat(jdbc.queryForObject("select status from trolleys where id=?", String.class, replacement)).isEqualTo("AVAILABLE");
        assertThat(jdbc.queryForObject("select status from station_visits where id=?", String.class, f.visit())).isEqualTo("RECEIVED");
    }


    @Test void givenStorageOnlyRoleWhenConfiguringUnitsThenStationsAreNotRequired() throws Exception {
        String admin = login("admin", "PC"), suffix = UUID.randomUUID().toString();
        BackendFixture f = givenDispatchedLot("PROCESS");
        Reply role = call("POST", "/api/v1/access-roles", Map.of("name", "Storage BDD " + suffix,
                "modules", List.of("storage"), "pcAccess", true, "padAccess", false), admin);
        assertThat(role.status()).as(role.body().toString()).isEqualTo(200);
        String code = role.body().path("code").asText(), username = "storage-bdd-" + suffix;
        assertThat(call("POST", "/api/v1/users", Map.of("username", username, "displayName", username,
                "initialPassword", "1234", "role", code), admin).status()).isEqualTo(200);
        Reply initialLogin = call("POST", "/api/v1/auth/login",
                Map.of("username", username, "password", "1234", "clientType", "PC"), null);
        assertThat(call("GET", "/api/v1/stations", null, initialLogin.body().path("accessToken").asText()).status()).isEqualTo(403);
        String pc = login(username, "PC");
        assertThat(call("POST", "/api/v1/auth/login", Map.of("username",username,"password","5678","clientType","PAD"),null).status()).isEqualTo(403);
        String stationCode = jdbc.queryForObject("select code from stations where id=?", String.class, f.station());
        jdbc.update("update stations set active=false where id=?", f.station());
        assertThat(call("GET", "/api/v1/storage-units", null, pc).status()).isEqualTo(200);
        assertThat(call("GET", "/api/v1/stations", null, pc).status()).isEqualTo(403);
        assertThat(call("PUT", "/api/v1/access-roles/" + code, Map.of("modules", List.of()), admin).status()).isEqualTo(200);
        assertThat(call("GET", "/api/v1/stations", null, pc).status()).isEqualTo(401);
        pc=login(username,"PC");
        assertThat(call("GET", "/api/v1/stations", null, pc).status()).isEqualTo(403);
    }

    @Test void givenOwnedDispatchedLotWhenConfiguratorReplacesThroughBothEndpointsThenOwnershipAndResponseShapesArePreserved() throws Exception {
        String admin = login("admin", "PC");
        BackendFixture f = givenDispatchedLot("PROCESS");
        String owner = "bdd-owner-" + UUID.randomUUID(), outsider = "bdd-outsider-" + UUID.randomUUID();
        for (String username : List.of(owner, outsider)) {
            assertThat(call("POST", "/api/v1/users", Map.of("username", username, "displayName", username,
                    "initialPassword", "1234", "role", "STYLE_CONFIGURATOR"), admin).status()).isEqualTo(200);
        }
        jdbc.update("update styles set created_by=(select id from users where username=?) where id=?", owner, f.style());
        givenStationZero(); // Style Configurator loading is automatic, with no station grant.
        String pc = login(owner, "PC"), pad = login(owner, "PAD"), other = login(outsider, "PAD");
        UUID first = givenTrolley(), second = givenTrolley();
        assertThat(call("POST", "/api/v1/lots/" + f.lot() + "/trolley-link", Map.of("trolleyId", first), other).status()).isEqualTo(403);
        Reply linked = call("POST", "/api/v1/lots/" + f.lot() + "/trolley-link", Map.of("trolleyId", first), pad);
        assertThat(linked.status()).as(linked.body().toString()).isEqualTo(200);
        assertThat(linked.body().path("trolley_id").asText()).isEqualTo(first.toString());
        Reply replaced = call("PUT", "/api/v1/lots/" + f.lot() + "/trolley", Map.of("trolleyId", second), pc);
        assertThat(replaced.status()).as(replaced.body().toString()).isEqualTo(200);
        assertThat(replaced.body().path("id").asText()).isEqualTo(f.lot().toString());
        assertThat(replaced.body().path("trolley_id").asText()).isEqualTo(second.toString());
        assertThat(call("DELETE", "/api/v1/lots/" + f.lot() + "/trolley", null, pad).status()).isEqualTo(409);
        assertThat(call("GET", "/api/v1/lots?status=DISPATCHED&search=" + f.lot(), null, other).body().path("totalElements").asInt()).isZero();
        placements.receiveAndPlace(f.visit(), f.actor(), new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA, f.execution(), null));
        assertThat(call("PUT", "/api/v1/lots/" + f.lot() + "/trolley", Map.of("trolleyId", first), pc).status()).isEqualTo(409);
    }

    @Test void givenRouteWithNextProcessWhenReadingProgressThenBothNamingConventionsExposeNullableMetadata() {
        BackendFixture f = givenDispatchedLot("PROCESS");
        UUID station = UUID.randomUUID(), process = UUID.randomUUID(), route = UUID.randomUUID(), visit = UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)", station, "BDD-N-" + station, "Next station");
        jdbc.update("insert into processes(id,code,name,station_id,nfc_mode,quality) values (?,?,?,?,'DEVICES',true)", process, "BDD-NP-" + process, "Next quality", station);
        jdbc.update("insert into lot_route_entries(id,lot_id,station_id,sequence_no,status) values (?,?,?,2,'EXPECTED')", route, f.lot(), station);
        jdbc.update("insert into station_visits(id,lot_id,station_id,lot_route_entry_id,status) values (?,?,?,?,'EXPECTED')", visit, f.lot(), station, route);
        jdbc.update("insert into process_executions(id,station_visit_id,process_id,sequence_no,status,reason) values (?,?,?,1,'BLOCKED','Waiting')", UUID.randomUUID(), visit, process);
        var camel = notifications.currentPayload(Map.of("lotId", f.lot()));
        assertThat(camel).containsEntry("nextProcessNfcMode", "DEVICES").containsEntry("nextProcessQuality", true).containsEntry("nextProcessReason", "Waiting");
        assertThat(camel).containsEntry("currentProcessNfcMode", "PROCESS").containsEntry("currentProcessQuality", false).containsEntry("currentProcessReason", null);
        var snake = jdbc.queryForMap("select " + LotProgressSql.columns(false) + " from lots l " + LotProgressSql.JOIN + " where l.id=?", f.lot());
        assertThat(snake).containsEntry("next_process_nfc_mode", "DEVICES").containsEntry("next_process_quality", true).containsEntry("next_process_reason", "Waiting");
        jdbc.update("update process_executions set status='COMPLETED' where station_visit_id in (?,?)", f.visit(), visit);
        var finished = notifications.currentPayload(Map.of("lotId", f.lot()));
        assertThat(finished).containsEntry("currentProcessNfcMode", null).containsEntry("currentProcessQuality", null).containsEntry("nextProcessReason", null);
    }

    @Test void notificationExecutionListsStayScopedWhileStationAndRouteSummariesRemainAvailable() throws Exception {
        String admin=login("admin","PC");
        BackendFixture f=givenDispatchedLot("PROCESS");
        UUID user=givenAssignedRecipient(f,admin),subsequent=givenAssignedRecipient(f,admin);
        jdbc.update("update user_process_assignments set process_id=? where user_id=?",f.secondProcess(),subsequent);
        String username=jdbc.queryForObject("select username from users where id=?",String.class,user);
        var messaging=Mockito.mock(SimpMessagingTemplate.class);
        var service=new NotificationService(jdbc,json,messaging);
        service.incoming(f.station(),Map.of("lotId",f.lot(),"destinationStationId",f.station()));
        JsonNode saved=json.readTree(jdbc.queryForObject("select payload::text from notifications where recipient_user_id=? and payload->>'lotId'=?",String.class,user,f.lot().toString()));
        assertThat(saved.path("processExecutions").size()).isEqualTo(1);
        assertThat(saved.path("processExecutions").get(0).path("process_id").asText()).isEqualTo(f.process().toString());
        JsonNode later=json.readTree(jdbc.queryForObject("select payload::text from notifications where recipient_user_id=? and payload->>'lotId'=?",String.class,subsequent,f.lot().toString()));
        assertThat(later.path("processExecutions").size()).isEqualTo(1);
        assertThat(later.path("processExecutions").get(0).path("process_id").asText()).isEqualTo(f.secondProcess().toString());
        var direct=ArgumentCaptor.forClass(Object.class);
        Mockito.verify(messaging).convertAndSendToUser(ArgumentMatchers.eq(username),ArgumentMatchers.eq("/queue/events"),direct.capture());
        assertThat(json.valueToTree(direct.getValue()).path("processExecutions").size()).isEqualTo(1);
        var topic=ArgumentCaptor.forClass(Object.class);
        Mockito.verify(messaging).convertAndSend(ArgumentMatchers.eq("/topic/stations/"+f.station()),topic.capture());
        assertThat(json.valueToTree(topic.getValue()).path("processExecutions").size()).isEqualTo(2);
        String token=login(username,"PAD");
        jdbc.update("update user_process_assignments set active_on_shift=false where user_id=?",user);
        jdbc.update("update process_executions set status='SKIPPED',reason='Not needed' where id=?",f.execution());
        JsonNode rest=call("GET","/api/v1/notifications?search="+f.lot(),null,token).body().path("items").get(0).path("payload");
        assertThat(rest.path("processExecutions").size()).isEqualTo(1);
        assertThat(rest.path("processExecutions").get(0).path("status").asText()).isEqualTo("SKIPPED");
        assertThat(rest.path("currentProcessId").asText()).isEqualTo(f.secondProcess().toString());
        Mockito.clearInvocations(messaging);
        service.lotUpdated(f.lot());
        var update=ArgumentCaptor.forClass(Object.class);
        Mockito.verify(messaging).convertAndSendToUser(ArgumentMatchers.eq(username),ArgumentMatchers.eq("/queue/events"),update.capture());
        assertThat(json.valueToTree(update.getValue()).path("processExecutions").size()).isEqualTo(1);
        for(String role:List.of("NW","ADMIN_IT","PRODUCTION_MANAGER","TOP_MANAGER")){
            jdbc.update("update user_roles set role_id=(select id from roles where code=?) where user_id=?",role,user);
            // Test the shared projection independently of role/channel login rules.
            var projection=jdbc.queryForMap("select "+NotificationService.livePayload(true)+" payload from notifications n "+NotificationService.LIVE_JOIN+NotificationService.LIVE_COLUMNS+" where n.recipient_user_id=? and n.payload->>'lotId'=?",user,f.lot().toString());
            assertThat(json.readTree(projection.get("payload").toString()).path("processExecutions").size()).as(role).isEqualTo(2);
        }
        jdbc.update("update user_roles set role_id=(select id from roles where code='PROCESS_MANAGER') where user_id=?",user);
        jdbc.update("update processes set active=false where id=?",f.process());
        JsonNode inactive=call("GET","/api/v1/notifications?search="+f.lot(),null,token).body().path("items").get(0).path("payload");
        assertThat(inactive.path("processExecutions").size()).isZero();
    }

    @Test void storageLabelsRefreshAndClearAcrossRestAndBothLiveChannels() throws Exception {
        BackendFixture f=givenDispatchedLot("PROCESS");
        UUID user=givenAssignedRecipient(f,login("admin","PC"));
        String username=jdbc.queryForObject("select username from users where id=?",String.class,user);
        UUID area=UUID.randomUUID(),unit=UUID.randomUUID();
        jdbc.update("insert into storage_locations(id,code,name,active) values (?,?,'Rack 1',false)",unit,"RACK-"+unit);
        jdbc.update("update lots set current_location_type='STORAGE',current_location_id=? where id=?",unit,f.lot());
        var messaging=Mockito.mock(SimpMessagingTemplate.class);
        var service=new NotificationService(jdbc,json,messaging);
        service.incoming(f.station(),Map.of("lotId",f.lot(),"destinationStationId",f.station()));
        jdbc.update("update notifications set payload=payload || '{\"storageUnitName\":\"STALE\"}'::jsonb where recipient_user_id=?",user);
        String token=login(username,"PAD");
        JsonNode stored=call("GET","/api/v1/notifications?search="+f.lot(),null,token).body().path("items").get(0).path("payload");
        assertThat(stored.path("storageUnitName").asText()).isEqualTo("Rack 1");
        assertThat(stored.path("storageUnitCode").asText()).isEqualTo("RACK-"+unit);
        jdbc.update("update lots set current_location_type='PROCESS_AREA',current_location_id=? where id=?",f.station(),f.lot());
        Mockito.clearInvocations(messaging);
        service.lotUpdated(f.lot());
        var direct=ArgumentCaptor.forClass(Object.class);
        Mockito.verify(messaging).convertAndSendToUser(ArgumentMatchers.eq(username),ArgumentMatchers.eq("/queue/events"),direct.capture());
        var topic=ArgumentCaptor.forClass(Object.class);
        Mockito.verify(messaging).convertAndSend(ArgumentMatchers.eq("/topic/stations/"+f.station()),topic.capture());
        JsonNode rest=call("GET","/api/v1/notifications?search="+f.lot(),null,token).body().path("items").get(0).path("payload");
        for(JsonNode payload:List.of(rest,json.valueToTree(direct.getValue()),json.valueToTree(topic.getValue())))
            for(String label:List.of("storageUnitName","storageUnitCode")){
                assertThat(payload.has(label)).as(label).isTrue();
                assertThat(payload.path(label).isNull()).as(label).isTrue();
            }
    }

    @Test void reportExportsRequireDatesAndExecuteEveryIndividualReportQuery()throws Exception{
        String token=login("admin","PC");
        var catalog=call("GET","/api/v1/reports/catalog",null,token).body();
        assertThat(catalog).hasSize(8);
        Map<String,String> reportIds=new HashMap<>();
        catalog.forEach(item->reportIds.put(item.get("key").asText(),item.get("id").asText()));
        assertThat(call("POST","/api/v1/reports/"+reportIds.get("style-lot-production")+"/export",Map.of("format","csv"),token).status()).isEqualTo(400);
        assertThat(call("POST","/api/v1/reports/"+reportIds.get("daily-production-summary")+"/export",Map.of("format","csv","from","2026-01-01","to","2026-01-02"),token).status()).isEqualTo(400);
        assertThat(call("GET","/api/v1/reports/"+reportIds.get("style-lot-production")+"/export",null,token).status()).isEqualTo(405);
        String today=LocalDate.now().toString();
        UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class);
        String suffix=UUID.randomUUID().toString();UUID station=UUID.randomUUID(),process=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)",station,"EXPORT-S-"+suffix,"Export station");
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,?,?)",process,"EXPORT-P-"+suffix,"Export process",station);
        UUID exportStyle=production.createConfiguredStyle("EXPORT-"+suffix,null,actor,List.of(process));production.release(exportStyle);
        UUID exportLot=production.createLots(exportStyle,1,5,actor).getFirst();
        for(String key:List.of("style-lot-production","station-processing-time","delay-bottleneck",
            "lot-movement-traceability","storage-waiting-time","trolley-utilization","operator-activity")){
            Map<String,Object> request=new LinkedHashMap<>(Map.of("format","csv","from",today,"to",today));
            if(key.equals("style-lot-production")){
                request.put("styleIds",List.of(exportStyle));
                request.put("lotIds",List.of(exportLot));
            }
            BinaryReply report=download("/api/v1/reports/"+reportIds.get(key)+"/export",request,token);
            assertThat(report.status()).as(key).isEqualTo(200);
            assertThat(report.headers().firstValue("Content-Disposition")).hasValueSatisfying(value->
                assertThat(value).contains("nw-track_"+key+"_"+today+"_to_"+today+".csv"));
            assertThat(report.body()).as(key).isNotEmpty();
        }
        BinaryReply daily=download("/api/v1/reports/"+reportIds.get("daily-production-summary")+"/export",Map.of("format","xlsx","from",today,"to",today),token);
        assertThat(daily.status()).isEqualTo(200);
        assertThat(daily.body()).startsWith((byte)'P',(byte)'K');
        assertThat(jdbc.queryForObject("select count(*) from report_export_history where status='COMPLETED'",Integer.class)).isEqualTo(8);
        String filters=jdbc.queryForObject("""
            select h.filters::text from report_export_history h
            join report_categories c on c.id=h.report_category_id
            where c.report_key='style-lot-production'
            order by h.requested_at desc limit 1
            """,String.class);
        assertThat(filters).contains(exportStyle.toString(),exportLot.toString(),"styleIds","lotIds");
        assertThat(jdbc.queryForObject("select count(*) from report_categories where active",Integer.class)).isEqualTo(8);
    }

    @Test void perStyleNumbersArePaddedAndUniqueAcrossConcurrentStyles()throws Exception{
        UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class);
        String suffix=UUID.randomUUID().toString();UUID station=UUID.randomUUID(),process=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)",station,"NUM-S-"+suffix,"Number station");
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,?,?)",process,"NUM-P-"+suffix,"Number process",station);
        UUID a=production.createConfiguredStyle("NUM-A-"+suffix,null,actor,List.of(process)),b=production.createConfiguredStyle("NUM-B-"+suffix,null,actor,List.of(process));
        production.release(a);production.release(b);
        try(var executor=Executors.newFixedThreadPool(2)){
            var first=executor.submit(()->production.createLots(a,3,null,actor));
            var second=executor.submit(()->production.createLots(b,3,null,actor));
            assertThat(first.get()).hasSize(3);assertThat(second.get()).hasSize(3);
        }
        for(UUID style:List.of(a,b)){
            var numbers=jdbc.queryForList("select lot_number from lots where style_id=? order by lot_sequence",String.class,style);
            String prefix=jdbc.queryForObject("select style_number from styles where id=?",String.class,style).replaceAll("[^A-Za-z0-9]","");
            assertThat(numbers.get(0)).isEqualTo("LOT-"+prefix+"-001");
            assertThat(numbers.get(1)).endsWith("-002");assertThat(numbers.get(2)).endsWith("-003");
        }
        assertThat(jdbc.queryForObject("select count(distinct lot_number) from lots where style_id in (?,?)",Integer.class,a,b)).isEqualTo(6);
        UUID cancelled=jdbc.queryForObject("select id from lots where style_id=? and lot_sequence=3",UUID.class,a);
        production.cancelLot(cancelled,"Do not reuse the number",actor);
        UUID next=production.createLot(a,null,actor);
        assertThat(jdbc.queryForObject("select lot_number from lots where id=?",String.class,next)).endsWith("-004");
        String existing=jdbc.queryForObject("select lot_number from lots where id=?",String.class,next);
        assertThatThrownBy(()->jdbc.update("insert into lots(id,style_id,lot_number,status) values (?,?,?,'READY')",UUID.randomUUID(),b,existing)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->jdbc.update("insert into lots(id,style_id,lot_number,lot_sequence,status) values (?,?,?,1,'READY')",UUID.randomUUID(),a,"DUP-"+suffix)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void styleBasedNumbersSanitizeAndContinueWithoutRenamingExistingLots()throws Exception{
        UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class);
        String suffix=UUID.randomUUID().toString().replace("-","");
        UUID station=UUID.randomUUID(),process=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,'Prefix station')",station,"PREFIX-S-"+suffix);
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,'Prefix process',?)",process,"PREFIX-P-"+suffix,station);
        UUID style=production.createConfiguredStyle("AB / 12-"+suffix,null,actor,List.of(process));production.release(style);
        UUID old=production.createLot(style,null,actor);
        jdbc.update("update lots set lot_number='LOT-1700000000000-149',lot_sequence=149 where id=?",old);
        jdbc.update("update styles set last_lot_sequence=149 where id=?",style);
        UUID next=production.createLot(style,null,actor);
        assertThat(jdbc.queryForObject("select lot_number from lots where id=?",String.class,next)).isEqualTo("LOT-AB__12"+suffix+"-150");
        assertThat(jdbc.queryForObject("select lot_number from lots where id=?",String.class,old)).isEqualTo("LOT-1700000000000-149");
        assertThatThrownBy(()->production.createStyle("AB / 12"+suffix,null,actor))
            .isInstanceOf(BusinessRuleException.class).hasMessageContaining("same lot prefix");
        assertThat(jdbc.queryForObject("select count(*) from styles where style_number=?",Integer.class,"AB / 12"+suffix)).isZero();
        assertThatThrownBy(()->production.createStyle(" / - ",null,actor))
            .isInstanceOf(BusinessRuleException.class).hasMessageContaining("letter or digit");
        UUID spacedStyle=production.createConfiguredStyle("WITH SPACE-"+suffix,null,actor,List.of(process));
        production.release(spacedStyle);
        UUID spacedLot=production.createLot(spacedStyle,null,actor);
        assertThat(jdbc.queryForObject("select lot_number from lots where id=?",String.class,spacedLot))
                .isEqualTo("LOT-WITH_SPACE"+suffix+"-001");
        // Different styles that sanitize identically cannot both reserve a prefix concurrently.
        try(var executor=Executors.newFixedThreadPool(2)){
            var a=executor.submit(()->{try{production.createStyle("RACE-"+suffix,null,actor);return true;}catch(BusinessRuleException ex){return false;}});
            var b=executor.submit(()->{try{production.createStyle("RACE/"+suffix,null,actor);return true;}catch(BusinessRuleException ex){return false;}});
            assertThat(List.of(a.get(),b.get())).containsExactlyInAnyOrder(true,false);
        }
    }

    @Test void dashboardAndReportFiltersCombineAndOfferScopedSearchableOptions()throws Exception{
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString();
        UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class);
        UUID s1=UUID.randomUUID(),s2=UUID.randomUUID(),p1=UUID.randomUUID(),p2=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,'First filter station'),(?,?,'Second filter station')",s1,"FILTER-S1-"+suffix,s2,"FILTER-S2-"+suffix);
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,'First filter process',?),(?,?,'Second filter process',?)",p1,"FILTER-P1-"+suffix,s1,p2,"FILTER-P2-"+suffix,s2);
        UUID style=production.createConfiguredStyle("FILTER-"+suffix,null,actor,List.of(p1,p2));production.release(style);
        var ids=production.createLots(style,2,null,actor);
        UUID otherStyle=production.createConfiguredStyle("FILTER-OTHER-"+suffix,null,actor,List.of(p1));production.release(otherStyle);
        UUID otherLot=production.createLots(otherStyle,1,null,actor).getFirst();
        for(String path:List.of("/api/v1/dashboard/lots","/api/v1/reports/lot-progress")){
            assertThat(call("POST",path,Map.of("styleIds",List.of(style,otherStyle)),admin).body().get("totalElements").asInt()).isEqualTo(3);
            assertThat(call("POST",path,Map.of("lotIds",List.of(ids.getFirst(),otherLot)),admin).body().get("totalElements").asInt()).isEqualTo(2);
            assertThat(call("POST",path,Map.of("styleIds",List.of(style),"lotIds",List.of(ids.getFirst(),otherLot)),admin).body().get("totalElements").asInt()).isEqualTo(1);
            assertThat(call("POST",path,Map.of("styleIds",List.of(style,style)),admin).status()).isEqualTo(400);
        }
        Map<String,Object> styleFilter=Map.of("styleIds",List.of(style));
        for(String path:List.of("/api/v1/dashboard/lots","/api/v1/reports/lot-progress")){
            var page=call("POST",path,Map.of("styleIds",List.of(style),"size",1),admin);
            assertThat(page.status()).as(page.body().toString()).isEqualTo(200);
            assertThat(page.body().get("totalElements").asInt()).isEqualTo(2);
            assertThat(page.body().get("items").size()).isEqualTo(1);
            assertThat(call("POST",path,Map.of("styleIds",List.of(style),"stationId",s2),admin).body().get("totalElements").asInt()).isZero();
            var any=call("POST",path,Map.of("styleIds",List.of(style),"stationId",s2,"processId",p2,"routeScope","ANY"),admin);
            assertThat(any.status()).as(any.body().toString()).isEqualTo(200);
            assertThat(any.body().get("totalElements").asInt()).isEqualTo(2);
            assertThat(call("POST",path,Map.of("styleIds",List.of(style),"stationId",s1,"processId",p2,"routeScope","ANY"),admin).body().get("totalElements").asInt()).isZero();
            assertThat(call("POST",path,Map.of("styleIds",List.of(style),"stationId",s1,"processId",p1,"lotIds",List.of(ids.get(0))),admin).body().get("totalElements").asInt()).isEqualTo(1);
            assertThat(call("POST",path,Map.of("styleIds",List.of(style),"status","COMPLETED"),admin).body().get("totalElements").asInt()).isZero();
            assertThat(call("POST",path,Map.of("styleIds",List.of(style),"routeScope","INVALID"),admin).status()).isEqualTo(400);
        }
        String filters="styleId="+style;
        assertThat(call("GET","/api/v1/displays/lots?"+filters+"&size=1",null,admin).body().get("items").size()).isEqualTo(1);
        assertThat(call("GET","/api/v1/displays/lots?"+filters+"&stationId="+s2,null,admin).body().get("totalElements").asInt()).isZero();
        assertThat(call("GET","/api/v1/displays/lots?"+filters+"&stationId="+s2+"&processId="+p2+"&routeScope=ANY",null,admin).body().get("totalElements").asInt()).isEqualTo(2);
        for(String module:List.of("dashboard","reports")){
            String base="/api/v1/"+module+"/filter-options/";
            assertThat(call("POST",base+"lots",Map.of("styleIds",List.of(style),"size",1),admin).body().get("totalElements").asInt()).isEqualTo(2);
            assertThat(call("POST",base+"styles",styleFilter,admin).body().get("items").get(0).get("id").asText()).isEqualTo(style.toString());
            assertThat(call("POST",base+"stations",styleFilter,admin).body().get("totalElements").asInt()).isEqualTo(1);
            assertThat(call("POST",base+"stations",Map.of("styleIds",List.of(style),"routeScope","ANY"),admin).body().get("totalElements").asInt()).isEqualTo(2);
            assertThat(call("POST",base+"processes",Map.of("styleIds",List.of(style),"routeScope","ANY"),admin).body().get("totalElements").asInt()).isEqualTo(2);
            assertThat(call("POST",base+"processes",Map.of("styleIds",List.of(style),"routeScope","ANY","search","Second"),admin).body().get("totalElements").asInt()).isEqualTo(1);
            assertThat(call("POST",base+"processes",Map.of("styleIds",List.of(style),"routeScope","ANY","stationId",s2),admin).body().get("items").get(0).get("id").asText()).isEqualTo(p2.toString());
            assertThat(call("POST",base+"stations",Map.of("styleIds",List.of(style),"routeScope","ANY","processId",p1),admin).body().get("totalElements").asInt()).isEqualTo(1);
            assertThat(call("POST",base+"invalid",Map.of(),admin).status()).isEqualTo(400);
        }
        String name="filter-reader-"+suffix;
        assertThat(call("POST","/api/v1/users",Map.of("username",name,"displayName",name,"initialPassword","1234","role","SUPERVISOR"),admin).status()).isEqualTo(200);
        String token=login(name,"PC");
        for(String module:List.of("dashboard","reports"))for(String type:List.of("lots","styles","stations","processes")){
            var page=call("POST","/api/v1/"+module+"/filter-options/"+type,Map.of("routeScope","ANY"),token);
            assertThat(page.status()).as(page.body().toString()).isEqualTo(200);
            assertThat(page.body().get("totalElements").asInt()).isPositive();
        }
        var before=call("GET","/api/v1/dashboard",null,admin).body();
        var after=call("GET","/api/v1/dashboard?"+filters+"&stationId="+s2,null,admin).body();
        assertThat(after.get("metrics")).isEqualTo(before.get("metrics"));
    }

    @Test void numberMigrationPreservesHistoricalNumbersAndContinuesEachStyle(){
        String schema="number_upgrade_"+UUID.randomUUID().toString().replace("-","");
        var source=new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword());
        Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).target("8").load().migrate();
        var legacy=new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl()+"&currentSchema="+schema,postgres.getUsername(),postgres.getPassword()));
        UUID style=UUID.randomUUID(),other=UUID.randomUUID(),lot=UUID.randomUUID();
        legacy.update("insert into styles(id,style_number,status) values (?,'OLD','RELEASED'),(?,'NEW','DRAFT')",style,other);
        legacy.update("insert into lots(id,style_id,lot_number,quantity,status) values (?,?,?,5,'READY')",lot,style,"LOT-1700000000000-47");
        legacy.update("insert into styles(id,style_number,status) values (?,'O L D','DRAFT')",UUID.randomUUID());
        UUID stale=UUID.randomUUID(),inactive=UUID.randomUUID(),occupied=UUID.randomUUID();
        legacy.update("insert into trolleys(id,code,status,active) values (?,'STALE','IN_USE',true),(?,'INACTIVE','IN_USE',false),(?,'OCCUPIED','IN_USE',true)",stale,inactive,occupied);
        legacy.update("insert into lot_trolley_assignments(id,lot_id,trolley_id) values (?,?,?)",UUID.randomUUID(),lot,occupied);
        Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).load().migrate();
        assertThat(legacy.queryForObject("select status from trolleys where id=?",String.class,stale)).isEqualTo("AVAILABLE");
        assertThat(legacy.queryForObject("select status from trolleys where id=?",String.class,inactive)).isEqualTo("INACTIVE");
        assertThat(legacy.queryForObject("select status from trolleys where id=?",String.class,occupied)).isEqualTo("IN_USE");
        assertThat(legacy.queryForObject("select lot_number from lots where id=?",String.class,lot)).isEqualTo("LOT-1700000000000-47");
        assertThat(legacy.queryForObject("select style_id from style_lot_number_prefixes where prefix='OLD'",UUID.class)).isEqualTo(style);
        assertThat(legacy.queryForObject("select last_lot_sequence from styles where id=?",Long.class,style)).isEqualTo(47L);
        assertThat(legacy.queryForObject("update styles set last_lot_sequence=last_lot_sequence+1 where id=? returning last_lot_sequence",Long.class,style)).isEqualTo(48L);
        assertThat(legacy.queryForObject("select last_lot_sequence from styles where id=?",Long.class,other)).isZero();
    }

    @Test void dashboardAndFactoryDisplaysProvideTheScreenMetricsAndReadableLotRows()throws Exception{
        String token=login("admin","PC"),suffix=UUID.randomUUID().toString(),styleNumber="DASH-"+suffix;
        Reply baseline=call("GET","/api/v1/dashboard",null,token);assertThat(baseline.status()).isEqualTo(200);
        var before=baseline.body().get("metrics");UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class);
        UUID station=UUID.randomUUID(),process=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)",station,"DASH-S-"+suffix,"Readable station");
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,?,?)",process,"DASH-P-"+suffix,"Readable process",station);
        UUID style=production.createConfiguredStyle(styleNumber,null,actor,List.of(process),7,12);production.release(style);
        var ids=jdbc.queryForList("select id from lots where style_id=? order by lot_sequence",UUID.class,style);
        String[] states={"READY","COMPLETED","CANCELLED","DISPATCHED","IN_PROCESS","IN_STORAGE","AT_STATION"};
        for(int i=0;i<states.length;i++){
            jdbc.update("update lots set status=? where id=?",states[i],ids.get(i));
            if(i>0)jdbc.update("update station_visits set status='RECEIVED' where lot_id=?",ids.get(i));
        }
        jdbc.update("update lots set completed_at=now(),current_location_type='COMPLETED' where id=?",ids.get(1));
        jdbc.update("update process_executions set status='PAUSED' where station_visit_id in(select id from station_visits where lot_id=?)",ids.get(4));
        jdbc.update("update process_executions set status='BLOCKED' where station_visit_id in(select id from station_visits where lot_id=?)",ids.get(6));
        jdbc.update("update lots set current_location_type='PROCESS_AREA',current_location_id=? where id=?",station,ids.get(4));
        UUID area=UUID.randomUUID(),unit=UUID.randomUUID(),trolley=UUID.randomUUID(),freeTrolley=UUID.randomUUID();
        jdbc.update("insert into storage_locations(id,code,name,active) values (?,?,'Readable storage',false)",unit,"DASH-U-"+suffix);
        jdbc.update("insert into storage_occupancies(id,lot_id,station_id,storage_location_id,stored_at) values (?,?,?,?,now())",UUID.randomUUID(),ids.get(5),station,unit);
        jdbc.update("update lots set current_location_type='STORAGE',current_location_id=? where id=?",unit,ids.get(5));
        jdbc.update("insert into trolleys(id,code,status) values (?,?,'IN_USE'),(?,?,'AVAILABLE')",trolley,"DASH-T-"+suffix,freeTrolley,"DASH-F-"+suffix);
        jdbc.update("insert into lot_trolley_assignments(id,lot_id,trolley_id) values (?,?,?)",UUID.randomUUID(),ids.get(3),trolley);
        jdbc.update("update lots set current_location_type='TROLLEY',current_location_id=? where id=?",trolley,ids.get(3));
        Reply dashboard=call("GET","/api/v1/dashboard?size=1&search=DASH-S-"+suffix,null,token);
        assertThat(dashboard.status()).as(dashboard.body().toString()).isEqualTo(200);
        var metrics=dashboard.body().get("metrics");
        assertThat(metrics.get("totalLots").asLong()).isEqualTo(before.get("totalLots").asLong()+7);
        assertThat(metrics.get("openLots").asLong()).isEqualTo(before.get("openLots").asLong()+5);
        assertThat(metrics.get("completedLots").asLong()).isEqualTo(before.get("completedLots").asLong()+1);
        assertThat(metrics.get("stylesWithLots").asLong()).isEqualTo(before.get("stylesWithLots").asLong()+1);
        assertThat(metrics.get("storedLots").asLong()).isEqualTo(before.get("storedLots").asLong()+1);
        assertThat(metrics.get("availableTrolleys").asLong()).isEqualTo(before.get("availableTrolleys").asLong()+1);
        assertThat(metrics.get("inTransitLots").asLong()).isEqualTo(before.get("inTransitLots").asLong()+1);
        assertThat(metrics.get("readyToStartLots").asLong()).isEqualTo(before.get("readyToStartLots").asLong()+1);
        assertThat(metrics.get("totalStationLotVisits").asLong()).isEqualTo(before.get("totalStationLotVisits").asLong()+4);
        assertThat(dashboard.body().get("refreshIntervalSeconds").asInt()).isEqualTo(5);
        OffsetDateTime.parse(dashboard.body().get("snapshotAt").asText());
        var row=dashboard.body().get("stations").get("items").get(0);assertThat(row.get("wip").asInt()).isEqualTo(4);
        double expected=Math.round(40000.0/metrics.get("totalStationLotVisits").asLong())/100.0;
        assertThat(row.get("share_percent").asDouble()).isEqualTo(expected);
        assertThat(call("GET","/api/v1/displays/factory-summary",null,token).body().get("metrics")).isEqualTo(metrics);
        Reply displayLots=call("GET","/api/v1/displays/lots?size=2&search="+styleNumber,null,token);
        assertThat(displayLots.status()).as(displayLots.body().toString()).isEqualTo(200);
        assertThat(displayLots.body().get("totalElements").asInt()).isEqualTo(7);assertThat(displayLots.body().get("items").size()).isEqualTo(2);
        Reply paused=call("GET","/api/v1/dashboard/lots/"+ids.get(4),null,token);
        assertThat(paused.body().get("current_process").asText()).isEqualTo("Readable process");
        assertThat(paused.body().get("current_process_status").asText()).isEqualTo("PAUSED");
        assertThat(paused.body().get("location_label").asText()).isEqualTo("Readable station");
        assertThat(call("GET","/api/v1/displays/lots/"+ids.get(6),null,token).body().get("current_process_status").asText()).isEqualTo("BLOCKED");
        assertThat(call("GET","/api/v1/displays/lots/"+ids.get(0),null,token).body().get("current_process_status").asText()).isEqualTo("PENDING");
        assertThat(call("GET","/api/v1/displays/lots/"+ids.get(5),null,token).body().get("location_label").asText()).isEqualTo("Storage Unit DASH-U-"+suffix);
        assertThat(call("GET","/api/v1/displays/lots/"+ids.get(3),null,token).body().get("location_label").asText()).isEqualTo("DASH-T-"+suffix);
        assertThat(call("GET","/api/v1/displays/lots/"+ids.get(1),null,token).body().get("completed_at").isNull()).isFalse();
        String viewer="dashboard-viewer-"+suffix;
        call("POST","/api/v1/users",Map.of("username",viewer,"displayName",viewer,"initialPassword","1234","role","TOP_MANAGER"),token);
        assertThat(call("GET","/api/v1/dashboard/lots/"+ids.get(0),null,login(viewer,"PC")).status()).isEqualTo(200);
        String scopedName="scoped-display-"+suffix;
        assertThat(call("POST","/api/v1/users",Map.of("username",scopedName,"displayName",scopedName,"initialPassword","1234","role","SUPERVISOR"),token).status()).isEqualTo(200);
        String scopedToken=login(scopedName,"PC");
        assertThat(call("GET","/api/v1/displays/lots",null,scopedToken).body().get("totalElements").asInt()).isPositive();
        assertThat(call("GET","/api/v1/dashboard/lots/"+ids.get(0),null,scopedToken).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/displays/lots/"+ids.get(0),null,scopedToken).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/displays/factory-summary",null,scopedToken).body().get("metrics").get("totalLots").asInt()).isPositive();
    }

    @Test void cancellationRetainsTrolleyUntilManualRemovalAndCannotReleaseItsNextAssignment()throws Exception{
        UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class);
        String suffix=UUID.randomUUID().toString();UUID station=UUID.randomUUID(),process=UUID.randomUUID(),trolley=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,'Cancel station')",station,"CANCEL-S-"+suffix);
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,'Cancel process',?)",process,"CANCEL-P-"+suffix,station);
        UUID style=production.createConfiguredStyle("CANCEL-"+suffix,null,actor,List.of(process));production.release(style);
        UUID first=production.createLot(style,null,actor),next=production.createLot(style,null,actor);
        jdbc.update("insert into trolleys(id,code) values (?,?)",trolley,"CANCEL-T-"+suffix);
        operations.linkTrolley(first,trolley,actor);production.cancelLot(first,"Cancelled",actor);
        assertThat(jdbc.queryForObject("select status from trolleys where id=?",String.class,trolley)).isEqualTo("IN_USE");
        assertThat(jdbc.queryForObject("select count(*) from lot_trolley_assignments where lot_id=? and released_at is null",Integer.class,first)).isEqualTo(1);
        String portal=login("admin","PC");
        assertThat(confirmRemoval(first,trolley,portal).status()).isEqualTo(200);
        operations.linkTrolley(next,trolley,actor);
        production.cancelLot(first,"Repeated request",actor);
        assertThat(jdbc.queryForObject("select status from trolleys where id=?",String.class,trolley)).isEqualTo("IN_USE");
        assertThat(jdbc.queryForObject("select lot_id from lot_trolley_assignments where trolley_id=? and released_at is null",UUID.class,trolley)).isEqualTo(next);
        jdbc.update("update trolleys set active=false where id=?",trolley);
        production.cancelLot(next,"Inactive trolley",actor);
        assertThat(confirmRemoval(next,trolley,portal).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select status from trolleys where id=?",String.class,trolley)).isEqualTo("INACTIVE");
    }

    @Test void progressReportsArePagedAndDashboardProgressUsesOnlyEffectiveProcesses()throws Exception{
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString();
        UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class),station=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,'Progress station')",station,"PROG-S-"+suffix);
        List<UUID> processes=List.of(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID());
        for(int i=0;i<processes.size();i++)jdbc.update("insert into processes(id,code,name,station_id) values (?,?,'Progress process',?)",processes.get(i),"PROG-P-"+i+suffix,station);
        UUID style=production.createConfiguredStyle("PROG-"+suffix,null,actor,processes);production.release(style);
        UUID lot=production.createLot(style,null,actor),untouched=production.createLot(style,null,actor);
        jdbc.update("update process_executions set status='COMPLETED' where process_id=? and station_visit_id in(select id from station_visits where lot_id=?)",processes.get(0),lot);
        jdbc.update("update process_executions set status='SKIPPED',reason='Intentional skip' where process_id=? and station_visit_id in(select id from station_visits where lot_id=?)",processes.get(1),lot);
        jdbc.update("update process_executions set status='SKIPPED',reason='Superseded by Manager route revision: test' where process_id=? and station_visit_id in(select id from station_visits where lot_id=?)",processes.get(2),lot);
        var detail=call("GET","/api/v1/dashboard/lots/"+lot,null,admin);
        assertThat(detail.status()).as(detail.body().toString()).isEqualTo(200);
        assertThat(detail.body().get("progress_percent").asDouble()).isEqualTo(66.67);
        assertThat(detail.body().get("completed_processes").asInt()).isEqualTo(2);
        assertThat(detail.body().get("total_processes").asInt()).isEqualTo(3);
        var report=call("POST","/api/v1/reports/lot-progress",Map.of("search","PROG-"+suffix,"size",1),admin);
        assertThat(report.status()).as(report.body().toString()).isEqualTo(200);
        assertThat(report.body().get("totalElements").asInt()).isEqualTo(2);
        assertThat(report.body().get("items").size()).isEqualTo(1);
        var page2=call("POST","/api/v1/reports/lot-progress",Map.of("search","PROG-"+suffix,"size",1,"page",1),admin);
        assertThat(page2.body().get("items").get(0).get("id")).isNotEqualTo(report.body().get("items").get(0).get("id"));
        var styles=call("GET","/api/v1/reports/style-progress?search=PROG-"+suffix,null,admin);
        assertThat(styles.status()).as(styles.body().toString()).isEqualTo(200);
        assertThat(styles.body().get("totalElements").asInt()).isEqualTo(1);
        assertThat(styles.body().get("items").get(0).get("progress_percent").asDouble()).isEqualTo(33.34);
        production.createConfiguredStyle("EMPTY-"+suffix,null,actor,processes);
        var empty=call("GET","/api/v1/reports/style-progress?search=EMPTY-"+suffix,null,admin).body().get("items").get(0);
        assertThat(empty.get("lot_count").asInt()).isZero();
        assertThat(empty.get("progress_percent").asInt()).isZero();
        assertThat(call("GET","/api/v1/displays/lots/"+untouched,null,admin).body().get("progress_percent").asInt()).isZero();
        jdbc.update("update lots set status='COMPLETED',completed_at=now() where id=?",untouched);
        assertThat(call("GET","/api/v1/displays/lots/"+untouched,null,admin).body().get("progress_percent").asInt()).isEqualTo(100);
        String scopedName="progress-reader-"+suffix;
        assertThat(call("POST","/api/v1/users",Map.of("username",scopedName,"displayName",scopedName,"initialPassword","1234","role","SUPERVISOR"),admin).status()).isEqualTo(200);
        String scoped=login(scopedName,"PC");
        var styleReport=call("GET","/api/v1/reports/style-progress",null,scoped);
        assertThat(styleReport.status()).isEqualTo(200);
        assertThat(styleReport.body().get("totalElements").asInt()).isPositive();
        var lotReport=call("POST","/api/v1/reports/lot-progress",Map.of(),scoped);
        assertThat(lotReport.status()).isEqualTo(200);
        assertThat(lotReport.body().get("totalElements").asInt()).isPositive();
    }

    @Test void productionTrendUsesFactoryDayAndHistoricalWorkInProgress()throws Exception{
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString();
        UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class),station=UUID.randomUUID(),process=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,'Trend station')",station,"TREND-S-"+suffix);
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,'Trend process',?)",process,"TREND-P-"+suffix,station);
        UUID style=production.createConfiguredStyle("TREND-"+suffix,null,actor,List.of(process));production.release(style);
        var ids=production.createLots(style,4,null,actor);
        var role=call("POST","/api/v1/access-roles",Map.of("name","Trend reader "+suffix,"modules",List.of("dashboard")),admin);
        assertThat(role.status()).as(role.body().toString()).isEqualTo(200);
        String code=role.body().get("code").asText(),name="trend-reader-"+suffix;
        var user=call("POST","/api/v1/users",Map.of("username",name,"displayName",name,"initialPassword","1234","role",code,"processAssignments",List.of(Map.of("processId",process,"activeOnShift",true))),admin);
        assertThat(user.status()).as(user.body().toString()).isEqualTo(200);
        try {
            String token=login(name,"PC");
            var now=jdbc.queryForObject("select now()",OffsetDateTime.class);
            var zone=ZoneId.of("Asia/Kolkata");
            var start=now.atZoneSameInstant(zone).toLocalDate().atStartOfDay(zone).toOffsetDateTime();
            var secondHour=start.plusHours(1).plusSeconds(1);
            var terminal=secondHour.isBefore(now)?secondHour:start;
            // Three lots entered yesterday; one stays open, one completes and one cancels today.
            for(UUID lot:ids.subList(0,3))jdbc.update("update station_visits set dispatched_at=? where lot_id=?",start.minusHours(1),lot);
            jdbc.update("update lots set status='IN_PROCESS' where id=?",ids.get(0));
            jdbc.update("update lots set status='COMPLETED',completed_at=? where id=?",terminal,ids.get(1));
            jdbc.update("update lots set status='CANCELLED',cancelled_at=? where id=?",terminal,ids.get(2));

            var response=call("GET","/api/v1/dashboard?size=1&search=nonexistent",null,token);
            assertThat(response.status()).as(response.body().toString()).isEqualTo(200);
            var trend=response.body().get("productionTrend");
            assertThat(trend.get("timezone").asText()).isEqualTo(zone.getId());
            assertThat(trend.get("date").asText()).isEqualTo(start.toLocalDate().toString());
            var points=trend.get("points");assertThat(points.size()).isBetween(1,24);
            int totalCompleted=0;
            for(var point:points){
                totalCompleted+=point.get("completed").asInt();
                var end=OffsetDateTime.parse(point.get("bucket_end").asText());
                assertThat(point.get("in_progress").asInt()).as("work in progress at %s",end).isEqualTo(end.isBefore(terminal)?3:1);
            }
            assertThat(totalCompleted).isEqualTo(1);
            int completedHour=(int)Duration.between(start,terminal).toHours();
            assertThat(points.get(completedHour).get("completed").asInt()).isEqualTo(1);
            assertThat(OffsetDateTime.parse(points.get(0).get("bucket_start").asText()).toInstant()).isEqualTo(start.toInstant());

            var display=call("GET","/api/v1/displays/factory-summary",null,token);
            assertThat(display.status()).as(display.body().toString()).isEqualTo(200);
            var displayTrend=display.body().get("productionTrend");
            assertThat(displayTrend.get("date")).isEqualTo(trend.get("date"));
            var displayPoint=displayTrend.get("points").get(completedHour);
            assertThat(displayPoint.get("bucket_start")).isEqualTo(points.get(completedHour).get("bucket_start"));
            assertThat(displayPoint.get("completed").asInt()).isEqualTo(1);
        } finally {
            String userId=user.body().get("id").asText();
            assertThat(call("PUT","/api/v1/users/"+userId+"/roles",Map.of("role","PROCESS_MANAGER"),admin).status()).isEqualTo(200);
            assertThat(call("DELETE","/api/v1/access-roles/"+code,null,admin).status()).isEqualTo(200);
        }
    }

    @Test void userStatusIsManagedThroughCreateEditAndExplicitStatusActions()throws Exception{
        String admin=login("admin","PC"),name="status-"+UUID.randomUUID();
        Reply created=call("POST","/api/v1/users",Map.of("username",name,"displayName","Status test","initialPassword","1234","role","PRODUCTION_MANAGER"),admin);
        assertThat(created.status()).isEqualTo(200);
        assertThat(created.body().get("status").asText()).isEqualTo("ACTIVE");
        String path="/api/v1/users/"+created.body().get("id").asText();
        var update=new HashMap<String,Object>(Map.of("username",name,"displayName","Status test","role","PRODUCTION_MANAGER","processAssignments",List.of(),"status","INACTIVE"));
        Reply inactive=call("PUT",path,update,admin);
        assertThat(inactive.status()).isEqualTo(200);
        assertThat(inactive.body().get("status").asText()).isEqualTo("INACTIVE");
        assertThat(inactive.body().get("enabled").asBoolean()).isFalse();
        update.remove("status");
        assertThat(call("PUT",path,update,admin).body().get("status").asText()).isEqualTo("INACTIVE");
        update.put("status","ACTIVE");
        assertThat(call("PUT",path,update,admin).body().get("status").asText()).isEqualTo("ACTIVE");
        update.put("status","UNKNOWN");
        assertThat(call("PUT",path,update,admin).status()).isEqualTo(400);
        assertThat(call("PATCH",path+"/status",Map.of("enabled",false),admin).status()).isEqualTo(405);
        assertThat(call("PUT",path+"/status",Map.of("status","INACTIVE"),admin).body().path("status").asText()).isEqualTo("INACTIVE");
    }

    @Test void givenPinAccountsWhenChangingAndResettingThenSessionsRotateAndAccountsNeverExpire() throws Exception {
        String admin=login("admin","PC"),name="pin-"+UUID.randomUUID();
        Reply created=call("POST","/api/v1/users",Map.of("username",name,"displayName","PIN user","initialPassword","0123","role","PRODUCTION_MANAGER"),admin);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        UUID id=UUID.fromString(created.body().path("id").asText());
        assertThat(created.body().path("initial_password_expires_at").isNull()).isTrue();
        String initial=call("POST","/api/v1/auth/login",Map.of("username",name,"password","0123","clientType","PC"),null).body().path("accessToken").asText();
        for(String path:List.of("/api/v1/trolleys","/api/v1/auth/refresh-tokens"))
            assertThat(call(path.endsWith("refresh-tokens")?"POST":"GET",path,null,initial).status()).isEqualTo(403);
        assertThat(call("POST","/api/v1/auth/change-password",Map.of("currentPassword","0123","newPassword","0123"),initial).status()).isEqualTo(400);
        assertThat(call("POST","/api/v1/auth/change-password",Map.of("currentPassword","9999","newPassword","0482"),initial).status()).isEqualTo(401);
        Reply changed=call("POST","/api/v1/auth/change-password",Map.of("currentPassword","0123","newPassword","0482"),initial);
        assertThat(changed.status()).as(changed.body().toString()).isEqualTo(200);
        String active=changed.body().path("authentication").path("accessToken").asText();
        assertThat(call("GET","/api/v1/auth/me",null,initial).status()).isEqualTo(401);
        assertThat(call("GET","/api/v1/auth/me",null,active).body().path("must_change_password").asBoolean()).isFalse();
        String refresh=call("POST","/api/v1/auth/refresh-tokens",null,active).body().path("refreshToken").asText();
        assertThat(call("PUT","/api/v1/users/"+id+"/password",Map.of("temporaryPassword","0482"),admin).status()).isEqualTo(400);
        assertThat(call("PUT","/api/v1/users/"+id+"/password",Map.of("temporaryPassword","1234"),admin).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/auth/me",null,active).status()).isEqualTo(401);
        assertThat(call("POST","/api/v1/auth/refresh",Map.of("refreshToken",refresh),null).status()).isEqualTo(401);
        // Legacy deadlines are ignored; no scheduler or user creation deletes accounts.
        jdbc.update("update users set initial_password_expires_at=now()-interval '1 day' where id=?",id);
        Reply resetLogin=call("POST","/api/v1/auth/login",Map.of("username",name,"password","1234","clientType","PC"),null);
        assertThat(resetLogin.status()).isEqualTo(200);
        String reset=resetLogin.body().path("accessToken").asText();
        assertThat(call("GET","/api/v1/trolleys",null,reset).status()).isEqualTo(403);
        assertThat(call("POST","/api/v1/users",Map.of("username",name+"-other","displayName","Other","initialPassword","1234","role","PRODUCTION_MANAGER"),admin).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from users where id=?",Integer.class,id)).isEqualTo(1);
        for(Object bad:List.of("123","12345","１２３４"," 1234",1234)) {
            assertThat(call("POST","/api/v1/auth/login",Map.of("username",name,"password",bad,"clientType","PC"),null).status()).isEqualTo(400);
            assertThat(call("PUT","/api/v1/users/"+id+"/password",Map.of("temporaryPassword",bad),admin).status()).isEqualTo(400);
        }
        for(int i=0;i<6;i++)assertThat(call("POST","/api/v1/auth/login",Map.of("username",name,"password","9999","clientType","PC"),null).status()).isEqualTo(401);
        assertThat(call("POST","/api/v1/auth/login",Map.of("username",name,"password","1234","clientType","PC"),null).status()).isEqualTo(200);
    }
    @Test void postgresPagingCountsFilteredRowsAndTreatsSearchAsLiteral(){
        String sql="select * from (values (1,'Alpha'),(2,'aLPha two'),(3,'100%_literal'),(4,'Beta')) sample(id,name) order by id";
        var first=Pages.query(jdbc,new Pages.Options(0,1,"alpha"),sql);
        var second=Pages.query(jdbc,new Pages.Options(1,1,"alpha"),sql);
        assertThat(first.totalElements()).isEqualTo(2);assertThat(first.items().getFirst().get("id")).isEqualTo(1);
        assertThat(second.items().getFirst().get("id")).isEqualTo(2);
        assertThat(first.items().getFirst()).doesNotContainKey("__page_order");
        var literal=Pages.query(jdbc,new Pages.Options(0,20,"%_"),sql);
        assertThat(literal.totalElements()).isEqualTo(1);assertThat(literal.items().getFirst().get("id")).isEqualTo(3);
        assertThat(Pages.query(jdbc,new Pages.Options(0,20,"' OR true --"),sql).items()).isEmpty();
        assertThat(Pages.query(jdbc,new Pages.Options(10,20,"alpha"),sql).totalElements()).isEqualTo(2);
    }

    @Test void styleConfiguratorCanManageProcessesTagsAndStorageOnPc()throws Exception{
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString().substring(0,8),username="config-manager-"+suffix;
        assertThat(call("POST","/api/v1/users",Map.of("username",username,"displayName","Configurator","initialPassword","1234","role","STYLE_CONFIGURATOR"),admin).status()).isEqualTo(200);
        String token=login(username,"PC"),processUid="CFG-P-"+suffix,storageUid="CFG-S-"+suffix,spareUid="CFG-T-"+suffix,trolleyUid="CFG-TR-"+suffix;
        for(String uid:List.of(processUid,storageUid,spareUid,trolleyUid))
            assertThat(call("POST","/api/v1/nfc-tags",Map.of("name",uid,"uid",uid),token).status()).isEqualTo(200);

        Reply process=call("POST","/api/v1/processes",Map.of(
            "code","CFG-P-"+suffix,"name","Configured process","stationReference","CFG-ST-"+suffix,
            "nfcMode","PROCESS","nfcUid",processUid),token);
        assertThat(process.status()).as(process.body().toString()).isEqualTo(200);
        Reply area=call("POST","/api/v1/storage-units",Map.of(
            "stationReference","CFG-ST-"+suffix,"code","CFG-A-"+suffix,"name","Configured area",
            "nfcUid",storageUid),token);
        assertThat(area.status()).as(area.body().toString()).isEqualTo(200);

        String trolleyTag=jdbc.queryForObject("select id::text from nfc_tags where uid=?",String.class,trolleyUid.toUpperCase(Locale.ROOT));
        Reply trolley=call("POST","/api/v1/trolleys",Map.of("code","CFG-TR-"+suffix),token);
        assertThat(trolley.status()).as(trolley.body().toString()).isEqualTo(200);
        Reply assigned=call("PUT","/api/v1/nfc-assignments/"+trolleyTag,Map.of("assetType","TROLLEY","assetId",trolley.body().path("id").asText(),"reason","Portal trolley tag assignment"),token);
        assertThat(assigned.status()).as(assigned.body().toString()).isEqualTo(200);
        assertThat(assigned.body().path("trolley_id").asText()).isEqualTo(trolley.body().path("id").asText());
        assertThat(call("GET","/api/v1/nfc-assignments/"+trolleyTag+"/history",null,token).status()).isEqualTo(200);
        assertThat(call("DELETE","/api/v1/nfc-assignments/"+trolleyTag,Map.of("reason","Portal trolley tag removal"),token).status()).isEqualTo(200);
        Reply reassigned=call("PUT","/api/v1/nfc-assignments/"+trolleyTag,Map.of("assetType","TROLLEY","assetId",trolley.body().path("id").asText(),"reason","Portal trolley tag reassignment"),token);
        assertThat(reassigned.status()).as(reassigned.body().toString()).isEqualTo(200);
        String spareId=jdbc.queryForObject("select id::text from nfc_tags where uid=?",String.class,spareUid.toUpperCase(Locale.ROOT));
        assertThat(call("PUT","/api/v1/nfc-tags/"+spareId,Map.of("name","Updated tag","uid",spareUid),token).status()).isEqualTo(200);
        assertThat(call("DELETE","/api/v1/nfc-tags/"+spareId,null,token).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/processes",null,token).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/storage-units",null,token).status()).isEqualTo(200);
    }

    @Test void repeatedStyleProcessesSurviveCreateDraftUpdateReleaseAndUnstartedRevision() throws Exception {
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString();
        UUID station=UUID.randomUUID(),first=UUID.randomUUID(),second=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)",station,"REPEAT-S-"+suffix,"Repeated work station");
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,?,?),(?,?,?,?)",
                first,"REPEAT-A-"+suffix,"First",station,second,"REPEAT-B-"+suffix,"Second",station);
        List<UUID> original=List.of(first,second,first);
        Reply created=call("POST","/api/v1/styles",Map.of("styleNumber","REPEAT-"+suffix,"processIds",original,"lotCount",1,"quantity",10),admin);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        UUID style=UUID.fromString(created.body().path("id").asText());
        List<UUID> edited=List.of(second,first,second,first);
        Reply updated=call("PUT","/api/v1/styles/"+style,Map.of("description","Repeated steps","processIds",edited,"lotCount",1,"quantity",10),admin);
        assertThat(updated.status()).as(updated.body().toString()).isEqualTo(200);
        assertThat(jdbc.queryForList("select process_id from style_processes where style_id=? order by sequence_no",UUID.class,style)).containsExactlyElementsOf(edited);
        Reply released=call("POST","/api/v1/styles/"+style+"/release",null,admin);
        assertThat(released.status()).as(released.body().toString()).isEqualTo(200);
        UUID lot=jdbc.queryForObject("select id from lots where style_id=?",UUID.class,style);
        assertThat(jdbc.queryForList("select pe.process_id from process_executions pe join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=? order by pe.sequence_no",UUID.class,lot)).containsExactlyElementsOf(edited);
        assertThat(jdbc.queryForObject("select count(distinct srp.style_process_id) from style_route_processes srp join style_route_entries sre on sre.id=srp.route_entry_id where sre.style_id=?",Integer.class,style)).isEqualTo(4);
        Reply revised=call("POST","/api/v1/styles/"+style+"/revisions/unstarted",Map.of("processIds",original,"reason","Keep each occurrence"),admin);
        assertThat(revised.status()).as(revised.body().toString()).isEqualTo(200);
        assertThat(revised.body().path("affectedLots").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForList("select pe.process_id from process_executions pe join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=? order by pe.sequence_no",UUID.class,lot)).containsExactlyElementsOf(original);
        Reply route=call("GET","/api/v1/styles/"+style+"/derived-route",null,admin);
        assertThat(route.body().get(0).path("processes").findValuesAsText("processId")).containsExactly(first.toString(),second.toString(),first.toString());
        UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class);
        UUID visit=jdbc.queryForObject("select id from station_visits where lot_id=?",UUID.class,lot);
        List<UUID> executions=jdbc.queryForList("select id from process_executions where station_visit_id=? order by sequence_no",UUID.class,visit);
        operations.linkTrolley(lot,givenTrolley(),actor);
        operations.dispatch(lot,actor);
        placements.receiveAndPlace(visit,actor,new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,executions.getFirst(),null));
        assertThatThrownBy(()->operations.transition(executions.get(2),"IN_PROGRESS",null,actor,false))
                .isInstanceOf(BusinessRuleException.class).extracting(e->((BusinessRuleException)e).code()).isEqualTo("PROCESS_ORDER_VIOLATION");
        for(UUID execution:executions){
            operations.transition(execution,"IN_PROGRESS",null,actor,false);
            operations.transition(execution,"COMPLETED",null,actor,false);
        }
        assertThat(jdbc.queryForObject("select count(*) from process_executions where station_visit_id=? and status='COMPLETED'",Integer.class,visit)).isEqualTo(3);
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,lot)).isEqualTo("COMPLETED");
    }

    @Test void repeatedProcessReturnsToAnEarlierStationThroughSeparateVisits() throws Exception {
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString();
        UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class);
        UUID washingStation=UUID.randomUUID(),dryingStation=UUID.randomUUID(),washing=UUID.randomUUID(),drying=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?),(?,?,?)",washingStation,"RETURN-A-"+suffix,"Washing",dryingStation,"RETURN-B-"+suffix,"Drying");
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,?,?),(?,?,?,?)",washing,"RETURN-W-"+suffix,"Washing",washingStation,drying,"RETURN-D-"+suffix,"Drying",dryingStation);
        List<UUID> sequence=List.of(washing,drying,washing);
        Reply created=call("POST","/api/v1/styles",Map.of("styleNumber","RETURN-"+suffix,"processIds",sequence,"lotCount",1,"quantity",10),admin);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        UUID style=UUID.fromString(created.body().path("id").asText());
        Reply edited=call("PUT","/api/v1/styles/"+style,Map.of("processIds",List.of(washing,washing,drying,washing),"lotCount",1,"quantity",10),admin);
        assertThat(edited.status()).as(edited.body().toString()).isEqualTo(200);
        Reply released=call("POST","/api/v1/styles/"+style+"/release",null,admin);
        assertThat(released.status()).as(released.body().toString()).isEqualTo(200);
        assertThat(jdbc.queryForList("select station_id from style_route_entries where style_id=? order by sequence_no",UUID.class,style)).containsExactly(washingStation,dryingStation,washingStation);
        UUID lot=jdbc.queryForObject("select id from lots where style_id=?",UUID.class,style);
        assertThat(jdbc.queryForObject("select count(*) from process_executions pe join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=?",Integer.class,lot)).isEqualTo(4);
        Reply revised=call("POST","/api/v1/styles/"+style+"/revisions/unstarted",Map.of("processIds",sequence,"reason","Return for the second washing"),admin);
        assertThat(revised.status()).as(revised.body().toString()).isEqualTo(200);
        List<UUID> visits=jdbc.queryForList("select sv.id from station_visits sv join lot_route_entries lr on lr.id=sv.lot_route_entry_id where sv.lot_id=? order by lr.sequence_no",UUID.class,lot);
        assertThat(visits).hasSize(3).doesNotHaveDuplicates();
        List<UUID> executions=jdbc.queryForList("select pe.id from process_executions pe join station_visits sv on sv.id=pe.station_visit_id join lot_route_entries lr on lr.id=sv.lot_route_entry_id where sv.lot_id=? order by lr.sequence_no,pe.sequence_no",UUID.class,lot);
        assertThat(executions).hasSize(3).doesNotHaveDuplicates();
        for(int index=0;index<visits.size();index++){
            operations.linkTrolley(lot,givenTrolley(),actor);
            operations.dispatch(lot,actor);
            placements.receiveAndPlace(visits.get(index),actor,new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,executions.get(index),null));
            Reply washingQueue=call("GET","/api/v1/stations/"+washingStation+"/work-in-progress",null,admin);
            assertThat(washingQueue.status()).as(washingQueue.body().toString()).isEqualTo(200);
            assertThat(washingQueue.body().path("totalElements").asInt()).isEqualTo(index==1?0:1);
            assertThat(jdbc.queryForObject("select current_route_sequence from lots where id=?",Integer.class,lot)).isEqualTo(index+1);
            if(index==0){
                assertThatThrownBy(()->operations.transition(executions.get(2),"IN_PROGRESS",null,actor,false))
                        .isInstanceOf(BusinessRuleException.class).extracting(e->((BusinessRuleException)e).code()).isEqualTo("PROCESS_NOT_AT_STATION");
            }
            operations.transition(executions.get(index),"IN_PROGRESS",null,actor,false);
            operations.transition(executions.get(index),"COMPLETED",null,actor,false);
            if(index==0){
                Reply ready=call("GET","/api/v1/displays/stations/"+washingStation+"/overview?styleId="+style,null,admin);
                assertThat(ready.status()).as(ready.body().toString()).isEqualTo(200);
                assertThat(ready.body().path("queues").path("readyToDispatch").path("totalElements").asInt()).isEqualTo(1);
            }
        }
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,lot)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select count(*) from process_executions pe join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=? and pe.status='COMPLETED'",Integer.class,lot)).isEqualTo(3);
    }

    @Test void inProgressRevisionCanAppendAReturnVisitForARepeatedProcess() throws Exception {
        BackendFixture f=givenDispatchedLot("PROCESS");
        UUID station=UUID.randomUUID(),process=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)",station,"REV-RETURN-"+station,"Intervening station");
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,?,?)",process,"REV-RETURN-P-"+process,"Intervening work",station);
        placements.receiveAndPlace(f.visit(),f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,f.execution(),null));
        operations.transition(f.execution(),"IN_PROGRESS",null,f.actor(),false);
        operations.transition(f.execution(),"COMPLETED",null,f.actor(),false);
        var revised=revisions.revise(f.style(),null,List.of(f.process(),f.secondProcess(),process,f.process()),null,
                "Return after intervening work",StyleRevisionService.Scope.ALL_IN_PROGRESS,f.actor(),"NW");
        assertThat(revised.affectedLots()).isEqualTo(1);
        assertThat(jdbc.queryForList("select pe.process_id from process_executions pe join station_visits sv on sv.id=pe.station_visit_id join lot_route_entries lr on lr.id=sv.lot_route_entry_id where sv.lot_id=? and lr.sequence_no>1 order by lr.sequence_no,pe.sequence_no",UUID.class,f.lot())).containsExactly(f.secondProcess(),process,f.process());
        assertThat(jdbc.queryForList("select station_id from lot_route_entries where lot_id=? and sequence_no>1 order by sequence_no",UUID.class,f.lot())).containsExactly(f.station(),station,f.station());
    }

    @Test void inProgressRevisionSkipsOnlyTheCompletedOccurrenceOfARepeatedProcess() throws Exception {
        BackendFixture f=givenDispatchedLot("PROCESS");
        placements.receiveAndPlace(f.visit(),f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,f.execution(),null));
        operations.transition(f.execution(),"IN_PROGRESS",null,f.actor(),false);
        operations.transition(f.execution(),"COMPLETED",null,f.actor(),false);
        var revision=revisions.revise(f.style(),null,List.of(f.process(),f.process(),f.secondProcess()),null,
                "Repeat the first process",StyleRevisionService.Scope.ALL_IN_PROGRESS,f.actor(),"NW");
        assertThat(revision.affectedLots()).isEqualTo(1);
        assertThat(jdbc.queryForList("select pe.process_id from process_executions pe join station_visits sv on sv.id=pe.station_visit_id join lot_route_entries lr on lr.id=sv.lot_route_entry_id where sv.lot_id=? and lr.sequence_no=(select current_route_sequence from lots where id=?) order by pe.sequence_no",UUID.class,f.lot(),f.lot())).containsExactly(f.process(),f.secondProcess());
        assertThat(jdbc.queryForObject("select count(*) from process_executions pe join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=? and pe.process_id=? and pe.status='COMPLETED'",Integer.class,f.lot(),f.process())).isEqualTo(1);
    }

    @Test void plannedLotsAreGeneratedAtReleaseAndConfiguratorOwnsAllLotsOfTheirStyles()throws Exception{
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString(),owner="lot-owner-"+suffix,other="lot-other-"+suffix;
        for(String name:List.of(owner,other))assertThat(call("POST","/api/v1/users",Map.of("username",name,"displayName",name,"initialPassword","1234","role","STYLE_CONFIGURATOR"),admin).status()).isEqualTo(200);
        String creator=login(owner,"PC"),outsider=login(other,"PC");
        UUID station=UUID.randomUUID(),process=UUID.randomUUID(),secondProcess=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)",station,"LM-S-"+suffix,"Lot station");
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,?,?),(?,?,?,?)",
            process,"LM-P-"+suffix,"Lot process",station,secondProcess,"LM-P2-"+suffix,"Second lot process",station);
        Reply style=call("POST","/api/v1/styles",Map.of("styleNumber","LM-"+suffix,"processIds",List.of(process.toString()),"lotCount",3,"quantity",10),creator);
        assertThat(style.status()).as(style.body().toString()).isEqualTo(200);String styleId=style.body().get("id").asText();
        String styleLots="/api/v1/styles/"+styleId+"/lots";
        Reply updated=call("PUT","/api/v1/styles/"+styleId,Map.of(
            "description","Updated draft","processIds",List.of(process,secondProcess),"lotCount",2,"quantity",12),creator);
        assertThat(updated.status()).as(updated.body().toString()).isEqualTo(200);
        assertThat(updated.body().get("description").asText()).isEqualTo("Updated draft");
        assertThat(updated.body().get("lot_count").asInt()).isEqualTo(2);
        assertThat(call("PUT","/api/v1/styles/"+styleId,Map.of(
            "description","Forbidden","processIds",List.of(process),"lotCount",1,"quantity",1),outsider).status()).isEqualTo(403);
        assertThat(call("GET",styleLots,null,creator).body().get("totalElements").asInt()).isZero();
        assertThat(call("POST",styleLots,Map.of("lotCount",2),creator).status()).isEqualTo(409);
        assertThat(call("POST","/api/v1/styles/"+styleId+"/release",null,outsider).status()).isEqualTo(403);
        assertThat(call("POST","/api/v1/styles/"+styleId+"/release",null,creator).status()).isEqualTo(200);
        assertThat(call("POST","/api/v1/styles/"+styleId+"/release",null,admin).status()).isEqualTo(409);
        assertThat(call("PUT","/api/v1/styles/"+styleId,Map.of(
            "description","Too late","processIds",List.of(process),"lotCount",1,"quantity",1),creator).status()).isEqualTo(409);
        Reply initial=call("GET",styleLots,null,creator);
        assertThat(initial.body().get("totalElements").asInt()).isEqualTo(2);
        var numbers=new HashSet<String>();
        for(var lot:initial.body().get("items")){
            assertThat(lot.get("quantity").asInt()).isEqualTo(12);
            assertThat(lot.get("lot_number").asText()).matches("LOT-[A-Za-z0-9]+-[0-9]{3,}");numbers.add(lot.get("lot_number").asText());
            UUID.fromString(lot.get("id").asText());
        }
        assertThat(numbers).hasSize(2);
        // Admin-created lots of the configurator's style are visible to its owner too.
        Reply additional=call("POST",styleLots,Map.of("lotCount",2),admin);
        assertThat(additional.status()).as(additional.body().toString()).isEqualTo(200);
        assertThat(additional.body().get("createdCount").asInt()).isEqualTo(2);
        assertThat(additional.body().get("items").get(0).get("quantity").isNull()).isTrue();
        assertThat(call("GET",styleLots,null,creator).body().get("totalElements").asInt()).isEqualTo(4);
        assertThat(call("GET","/api/v1/lots",null,creator).body().get("totalElements").asInt()).isEqualTo(4);
        Reply details=call("GET","/api/v1/styles/"+styleId,null,creator);
        assertThat(details.body().get("lot_quantity").asInt()).isEqualTo(12);
        assertThat(details.body().get("total_quantity").asInt()).isEqualTo(24);
        assertThat(call("GET","/api/v1/lots",null,outsider).body().get("totalElements").asInt()).isZero();
        assertThat(call("GET",styleLots,null,outsider).status()).isEqualTo(403);
        assertThat(call("POST",styleLots,Map.of("lotCount",1),outsider).status()).isEqualTo(403);
        String lotId=initial.body().get("items").get(0).get("id").asText(),lotPath="/api/v1/lots/"+lotId;
        for(String path:List.of(lotPath,lotPath+"/timeline"))assertThat(call("GET",path,null,outsider).status()).isEqualTo(403);
        assertThat(call("POST",lotPath+"/cancel",Map.of("reason","Not my lot"),outsider).status()).isEqualTo(403);
        assertThat(call("GET","/api/v1/ui/lookups",null,creator).body().get("styles").get("totalElements").asInt()).isEqualTo(1);
        assertThat(call("GET","/api/v1/ui/lookups",null,outsider).body().get("styles").get("totalElements").asInt()).isZero();
        assertThat(call("POST",styleLots,Map.of("lotCount",0),creator).status()).isEqualTo(400);
        assertThat(call("POST",styleLots,Map.of("lotCount",1,"quantity",0),creator).status()).isEqualTo(400);
        assertThat(call("GET",styleLots,null,creator).body().get("totalElements").asInt()).isEqualTo(4);
        // Lot Management allows choosing and releasing a trolley without general configuration access.
        Reply trolley=call("POST","/api/v1/trolleys",Map.of("code","LM-T-"+suffix),admin);
        String trolleyId=trolley.body().get("id").asText();
        givenStationZero(); // Style Configurator loading is automatic, with no station grant.
        String pad=login(owner,"PAD"),otherPad=login(other,"PAD"),uid="PAD-"+suffix;
        jdbc.update("insert into nfc_tags(id,uid,name,asset_type,trolley_id,active) values (?,?,?,'TROLLEY',?::uuid,true)",UUID.randomUUID(),uid.toUpperCase(),uid,trolleyId);
        assertThat(call("GET","/api/v1/styles",null,pad).body().get("totalElements").asInt()).isEqualTo(1);
        assertThat(call("GET",styleLots,null,pad).body().get("totalElements").asInt()).isEqualTo(4);
        assertThat(call("GET",styleLots,null,otherPad).status()).isEqualTo(403);
        assertThat(call("POST","/api/v1/nfc/resolve",Map.of("uid",uid),pad).status()).isEqualTo(200);
        assertThat(call("PUT",lotPath+"/trolley",Map.of("trolleyId",trolleyId),otherPad).status()).isEqualTo(403);
        String padLot=initial.body().get("items").get(1).get("id").asText();
        String padTrolley=call("POST","/api/v1/trolleys",Map.of("code","PAD-T-"+suffix),admin).body().get("id").asText();
        assertThat(call("PUT","/api/v1/lots/"+padLot+"/trolley",Map.of("trolleyId",padTrolley),pad).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select status from lots where id=?::uuid",String.class,padLot)).isEqualTo("DISPATCHED");
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id=?::uuid and event_type='INCOMING_LOT'",Integer.class,padLot)).isEqualTo(1);
        jdbc.update("insert into notifications(id,recipient_user_id,event_type,payload) select ?,id,'INCOMING_LOT',jsonb_build_object('lotId',?,'lotStatus','OLD') from users where username=?",UUID.randomUUID(),padLot,owner);
        Reply live=call("GET","/api/v1/notifications",null,pad);
        assertThat(live.status()).isEqualTo(200);
        assertThat(live.body().get("items").get(0).get("payload").get("lotStatus").asText()).isEqualTo("DISPATCHED");
        jdbc.update("update lots set version=version+1 where id=?::uuid",padLot);
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id=?::uuid and event_type='LOT_UPDATED'",Integer.class,padLot)).isGreaterThan(0);
        assertThat(call("POST",lotPath+"/trolley-link",Map.of("trolleyId",trolleyId),otherPad).status()).isEqualTo(403);
        assertThat(call("POST",lotPath+"/dispatch",null,pad).status()).isEqualTo(403);
        String pcLot=additional.body().get("items").get(1).get("id").asText();
        String pcTrolley=call("POST","/api/v1/trolleys",Map.of("code","PC-T-"+suffix),admin).body().get("id").asText();
        assertThat(call("PUT","/api/v1/lots/"+pcLot+"/trolley",Map.of("trolleyId",pcTrolley),creator).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select status from lots where id=?::uuid",String.class,pcLot)).isEqualTo("DISPATCHED");
        assertThat(call("GET","/api/v1/trolleys/available",null,creator).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/trolleys",null,creator).status()).isEqualTo(200);
        assertThat(call("PUT",lotPath+"/trolley",Map.of("trolleyId",trolleyId),outsider).status()).isEqualTo(403);
        Reply mapped=call("PUT",lotPath+"/trolley",Map.of("trolleyId",trolleyId),admin);
        assertThat(mapped.status()).as(mapped.body().toString()).isEqualTo(200);
        assertThat(mapped.body().get("trolley_id").asText()).isEqualTo(trolleyId);
        String second=additional.body().get("items").get(0).get("id").asText();
        assertThat(call("PUT","/api/v1/lots/"+second+"/trolley",Map.of("trolleyId",trolleyId),creator).status()).isEqualTo(409);
        assertThat(call("DELETE",lotPath+"/trolley",null,outsider).status()).isEqualTo(403);
        assertThat(call("DELETE",lotPath+"/trolley",null,admin).body().get("trolley_id").isNull()).isTrue();
        assertThat(jdbc.queryForObject("select status from trolleys where id=?::uuid",String.class,trolleyId)).isEqualTo("AVAILABLE");
        assertThat(call("DELETE",lotPath+"/trolley",null,admin).status()).isEqualTo(200);
        jdbc.update("update trolleys set active=false where id=?::uuid",trolleyId);
        assertThat(call("PUT",lotPath+"/trolley",Map.of("trolleyId",trolleyId),admin).status()).isEqualTo(409);
        jdbc.update("update trolleys set active=true where id=?::uuid",trolleyId);
        assertThat(call("PUT",lotPath+"/trolley",Map.of("trolleyId",trolleyId),admin).status()).isEqualTo(200);
        jdbc.update("update lots set status='DISPATCHED' where id=?::uuid",lotId);
        assertThat(call("DELETE",lotPath+"/trolley",null,creator).status()).isEqualTo(409);
        assertThat(call("POST",lotPath+"/dispatch",null,creator).status()).isEqualTo(403);
    }

    @Test void styleConfiguratorPadManagesTagsForAllAssetTypes()throws Exception{
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString(),user="tag-pad-"+suffix;
        assertThat(call("POST","/api/v1/users",Map.of("username",user,"displayName",user,"initialPassword","1234","role","STYLE_CONFIGURATOR"),admin).status()).isEqualTo(200);
        String pad=login(user,"PAD");
        UUID station=UUID.randomUUID(),process=UUID.randomUUID(),deviceProcess=UUID.randomUUID(),machine=UUID.randomUUID(),area=UUID.randomUUID(),unit=UUID.randomUUID(),trolley=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)",station,"TP-S-"+suffix,"Station");
        jdbc.update("insert into processes(id,code,name,station_id,nfc_mode) values (?,?,?,?, 'PROCESS'),(?,?,?,?, 'DEVICES')",process,"TP-P-"+suffix,"Process",station,deviceProcess,"TP-D-"+suffix,"Device process",station);
        jdbc.update("insert into machines(id,station_id,process_id,name,machine_type) values (?,?,?,?,?)",machine,station,deviceProcess,"Device","GENERAL");
        jdbc.update("insert into storage_locations(id,code,name,active) values (?,?,?,false)",unit,"TP-U-"+suffix,"Unit");
        jdbc.update("insert into trolleys(id,code) values (?,?)",trolley,"TP-T-"+suffix);
        for(String path:List.of("/api/v1/stations","/api/v1/processes","/api/v1/machines","/api/v1/storage-units","/api/v1/storage-units/"+unit,"/api/v1/storage-locations","/api/v1/trolleys"))
            assertThat(call("GET",path,null,pad).status()).as(path).isEqualTo(200);
        String uid=("TAG-"+suffix).toUpperCase();
        Reply created=call("POST","/api/v1/nfc-tags",Map.of("uid",uid,"name","Scanned "+suffix),pad);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        String tag=created.body().get("id").asText();
        assertThat(call("GET","/api/v1/nfc-tags/"+tag,null,pad).status()).isEqualTo(200);
        assertThat(call("PUT","/api/v1/nfc-tags/"+tag,Map.of("uid",uid,"name","Updated "+suffix),pad).status()).isEqualTo(200);
        var targets=Map.of("TROLLEY",trolley,"STATION",station,"PROCESS",process,"MACHINE",machine,"STORAGE_UNIT",unit);
        for(var target:targets.entrySet()){
            Reply assigned=call("PUT","/api/v1/nfc-assignments/"+tag,Map.of("assetType",target.getKey(),"assetId",target.getValue(),"reason","Scanned tag"),pad);
            assertThat(assigned.status()).as(target.getKey()+" "+assigned.body()).isEqualTo(200);
            if("STORAGE_UNIT".equals(target.getKey()))jdbc.update("update storage_locations set active=true where id=?",unit);
            assertThat(call("POST","/api/v1/nfc/resolve",Map.of("uid",uid),pad).status()).isEqualTo(200);
            if("STORAGE_UNIT".equals(target.getKey()))jdbc.update("update storage_locations set active=false where id=?",unit);
        }
        assertThat(call("GET","/api/v1/nfc-assignments/"+tag+"/history",null,pad).body().get("totalElements").asInt()).isEqualTo(5);
        assertThat(call("DELETE","/api/v1/nfc-assignments/"+tag,Map.of("reason","Replace tag"),pad).status()).isEqualTo(200);
        assertThat(call("DELETE","/api/v1/nfc-tags/"+tag,null,pad).status()).isEqualTo(200);
        assertThat(call("POST","/api/v1/stations",Map.of("code","NO","name","No","stationType","PRODUCTION"),pad).status()).isEqualTo(403);
    }

    @Test void lotQuantityEditingEnforcesOwnershipStagesAndAuditHistory()throws Exception{
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString();
        var tokens=new LinkedHashMap<String,String>();
        UUID owner=null;
        for(String role:List.of("STYLE_CONFIGURATOR","NW","ADMIN_IT","PRODUCTION_MANAGER")){
            String name=role+"-edit-"+suffix;
            Reply user=call("POST","/api/v1/users",Map.of("username",name,"displayName",name,"initialPassword","1234","role",role),admin);
            assertThat(user.status()).isEqualTo(200);
            if(role.equals("STYLE_CONFIGURATOR"))owner=UUID.fromString(user.body().get("id").asText());
            tokens.put(role,login(name,"PC"));
        }
        UUID station=UUID.randomUUID(),process=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)",station,"EDIT-S-"+suffix,"Edit station");
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,?,?)",process,"EDIT-P-"+suffix,"Edit process",station);
        UUID style=production.createConfiguredStyle("EDIT-"+suffix,"Editable",owner,List.of(process),1,10);
        assertThat(call("POST","/api/v1/styles/"+style+"/release",null,tokens.get("STYLE_CONFIGURATOR")).status()).isEqualTo(200);
        UUID lot=jdbc.queryForObject("select id from lots where style_id=?",UUID.class,style);
        String path="/api/v1/lots/"+lot,number=jdbc.queryForObject("select lot_number from lots where id=?",String.class,lot);
        int quantity=10;
        for(var entry:tokens.entrySet()){
            Reply edited=call("PUT",path,Map.of("quantity",++quantity,"reason","Count corrected by "+entry.getKey()),entry.getValue());
            assertThat(edited.status()).as(edited.body().toString()).isEqualTo(200);
            assertThat(edited.body().get("quantity").asInt()).isEqualTo(quantity);
            assertThat(edited.body().get("lot_number").asText()).isEqualTo(number);
            assertThat(edited.body().get("style_id").asText()).isEqualTo(style.toString());
        }
        assertThat(jdbc.queryForObject("select original_quantity from lots where id=?",Integer.class,lot)).isEqualTo(10);
        assertThat(jdbc.queryForObject("select count(*) from lot_quantity_changes where lot_id=?",Integer.class,lot)).isEqualTo(4);
        assertThat(jdbc.queryForObject("select count(*) from audit_log where object_id=? and action='UPDATE_QUANTITY'",Integer.class,lot)).isEqualTo(4);
        for(String role:List.of("STYLE_CONFIGURATOR","SUPERVISOR")){
            String name="outside-edit-"+role+suffix;
            assertThat(call("POST","/api/v1/users",Map.of("username",name,"displayName",name,"initialPassword","1234","role",role),admin).status()).isEqualTo(200);
            String token=login(name,"PC");
            assertThat(call("PUT",path,Map.of("quantity",100,"reason","Not permitted"),token).status()).isEqualTo(403);
        }
        for(String state:List.of("READY","AT_STATION","IN_STORAGE","IN_PROCESS","READY_FOR_DISPATCH","AT_QC")){
            jdbc.update("update lots set status=? where id=?",state,lot);
            Reply edited=call("PUT",path,Map.of("quantity",++quantity,"reason","Recount during "+state),tokens.get("STYLE_CONFIGURATOR"));
            assertThat(edited.status()).as(state+": "+edited.body()).isEqualTo(200);
            assertThat(edited.body().get("status").asText()).isEqualTo(state);
        }
        for(String state:List.of("DISPATCHED","COMPLETED","CANCELLED")){
            jdbc.update("update lots set status=? where id=?",state,lot);
            assertThat(call("PUT",path,Map.of("quantity",100,"reason","Blocked state"),admin).status()).isEqualTo(409);
        }
        assertThat(jdbc.queryForObject("select quantity from lots where id=?",Integer.class,lot)).isEqualTo(quantity);
        assertThat(jdbc.queryForObject("select count(*) from lot_quantity_changes where lot_id=?",Integer.class,lot)).isEqualTo(10);
        jdbc.update("update lots set status='READY' where id=?",lot);
        for(var invalid:List.of(Map.of("reason","Missing quantity"),Map.of("quantity",0,"reason","Zero"),Map.of("quantity",3,"reason"," "),Map.of("quantity",3)))
            assertThat(call("PUT",path,invalid,admin).status()).isEqualTo(400);
        UUID unset=production.createLot(style,null,owner);
        String unsetPath="/api/v1/lots/"+unset;
        assertThat(call("PUT",unsetPath,Map.of("quantity",25,"reason","First count"),tokens.get("STYLE_CONFIGURATOR")).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select original_quantity is null from lots where id=?",Boolean.class,unset)).isTrue();
        assertThat(jdbc.queryForObject("select old_quantity is null and new_quantity=25 and actor_id=? and reason='First count' from lot_quantity_changes where lot_id=?",Boolean.class,owner,unset)).isTrue();
        assertThat(call("PUT",unsetPath,Map.of("quantity",25,"reason","No change"),admin).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from lot_quantity_changes where lot_id=?",Integer.class,unset)).isEqualTo(1);
        UUID managerStyle=production.createConfiguredStyle("MGR-"+suffix,null,owner,List.of(process),1,null);
        assertThat(call("POST","/api/v1/styles/"+managerStyle+"/release",null,tokens.get("PRODUCTION_MANAGER")).status()).isEqualTo(200);
    }

    @Test void releaseWithUnspecifiedQuantityAndConcurrentLotBatchesUseGeneratedNumbers()throws Exception{
        String suffix=UUID.randomUUID().toString();UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class),station=UUID.randomUUID(),process=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)",station,"GEN-S-"+suffix,"Generated station");
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,?,?)",process,"GEN-P-"+suffix,"Generated process",station);
        UUID style=production.createConfiguredStyle("GEN-"+suffix,"Optional quantity",actor,List.of(process),2,null);
        assertThat(jdbc.queryForObject("select count(*) from lots where style_id=?",Integer.class,style)).isZero();
        production.release(style);
        assertThat(jdbc.queryForObject("select count(*) from lots where style_id=? and quantity is null and original_quantity is null",Integer.class,style)).isEqualTo(2);
        try(var executor=Executors.newFixedThreadPool(2)){
            var a=executor.submit(()->production.createLots(style,3,7,actor));
            var b=executor.submit(()->production.createLots(style,3,9,actor));
            assertThat(a.get()).hasSize(3);assertThat(b.get()).hasSize(3);
        }
        assertThat(jdbc.queryForObject("select count(distinct lot_number) from lots where style_id=?",Integer.class,style)).isEqualTo(8);
        assertThat(jdbc.queryForObject("select count(*) from lots where style_id=? and quantity=7",Integer.class,style)).isEqualTo(3);
        assertThat(jdbc.queryForObject("select count(*) from lots where style_id=? and quantity=9",Integer.class,style)).isEqualTo(3);
        assertThat(jdbc.queryForObject("select count(*) from station_visits where lot_id in(select id from lots where style_id=?)",Integer.class,style)).isEqualTo(8);
        revisions.revise(style,"Quantity now specified",List.of(process),11,"Record quantities",StyleRevisionService.Scope.UNSTARTED,actor,"NW");
        assertThat(jdbc.queryForObject("select count(*) from lots where style_id=? and quantity=11",Integer.class,style)).isEqualTo(8);
        assertThat(jdbc.queryForObject("select count(*) from lot_quantity_changes where lot_id in(select id from lots where style_id=?) and old_quantity is null",Integer.class,style)).isEqualTo(2);
        UUID invalid=production.createConfiguredStyle("INVALID-"+suffix,null,actor,List.of(),2,null);
        assertThatThrownBy(()->production.release(invalid)).isInstanceOf(BusinessRuleException.class);
        assertThat(jdbc.queryForObject("select status from styles where id=?",String.class,invalid)).isEqualTo("DRAFT");
        assertThat(jdbc.queryForObject("select count(*) from lots where style_id=?",Integer.class,invalid)).isZero();
    }
    @Test void v21ModuleIsolationDynamicRolesOwnershipAndScopedLookups()throws Exception{
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString().substring(0,8);
        assertThat(call("GET","/api/v1/modules",null,admin).body().get("items").size()).isGreaterThanOrEqualTo(9);
        assertThat(call("DELETE","/api/v1/access-roles/NW",null,admin).status()).isEqualTo(409);
        assertThat(call("PUT","/api/v1/access-roles/NW",Map.of("modules",List.of("dashboard")),admin).status()).isEqualTo(400);
        Reply module=call("POST","/api/v1/modules",Map.of("name","Custom "+suffix),admin);
        assertThat(module.status()).as(module.body().toString()).isEqualTo(200);String moduleKey=module.body().get("key").asText();
        assertThat(call("POST","/api/v1/modules",Map.of("name","CUSTOM "+suffix),admin).status()).isEqualTo(409);
        Reply role=call("POST","/api/v1/access-roles",Map.of("name","Scoped "+suffix,"modules",List.of("process",moduleKey)),admin);
        assertThat(role.status()).as(role.body().toString()).isEqualTo(200);String code=role.body().get("code").asText();
        assertThat(call("POST","/api/v1/access-roles",Map.of("name","SCOPED "+suffix,"modules",List.of()),admin).status()).isEqualTo(409);
        UUID station=UUID.randomUUID(),process=UUID.randomUUID(),outsideStation=UUID.randomUUID(),outside=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?),(?,?,?)",station,"SC-"+suffix,"Scoped",outsideStation,"OUT-"+suffix,"Outside");
        jdbc.update("insert into processes(id,code,name,station_id) values (?,?,?,?),(?,?,?,?)",process,"SC-P-"+suffix,"Scoped process",station,outside,"OUT-P-"+suffix,"Other process",outsideStation);
        String username="custom-"+suffix;
        Reply user=call("POST","/api/v1/users",Map.of("username",username,"displayName","Custom","initialPassword","1234","role",code,"processAssignments",List.of(Map.of("processId",process.toString(),"activeOnShift",true))),admin);
        assertThat(user.status()).isEqualTo(200);String userId=user.body().get("id").asText(),token=login(username,"PC");
        Reply me=call("GET","/api/v1/auth/me",null,token);assertThat(me.status()).isEqualTo(200);assertThat(me.body().get("modules").size()).isEqualTo(2);
        assertThat(call("GET","/api/v1/processes",null,token).body().get("items").size()).isEqualTo(1);
        assertThat(call("GET","/api/v1/processes/"+outside,null,token).status()).isEqualTo(403);
        assertThat(call("GET","/api/v1/ui/lookups",null,token).body().get("processes").get("items").size()).isEqualTo(1);
        String newUid="NEW-P-"+suffix;
        assertThat(call("POST","/api/v1/nfc-tags",Map.of("name",newUid,"uid",newUid),admin).status()).isEqualTo(200);
        assertThat(call("POST","/api/v1/processes",Map.of("name","Forbidden","stationNumber","OUT-"+suffix,"nfcMode","PROCESS","nfcUid",newUid),token).status()).isEqualTo(403);
        Reply createdProcess=call("POST","/api/v1/processes",Map.of("name","New scoped process","stationNumber","SC-"+suffix,"nfcMode","PROCESS","nfcUid",newUid),token);
        assertThat(createdProcess.status()).as(createdProcess.body().toString()).isEqualTo(200);
        assertThat(call("GET","/api/v1/processes/"+createdProcess.body().get("id").asText(),null,token).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select active_on_shift from user_process_assignments where user_id=?::uuid and process_id=?::uuid",Boolean.class,userId,createdProcess.body().get("id").asText())).isFalse();
        for(String path:List.of("/api/v1/storage-units","/api/v1/nfc-tags","/api/v1/users","/api/v1/access-roles","/api/v1/dashboard","/api/v1/reports/style-progress"))assertThat(call("GET",path,null,token).status()).as(path).isEqualTo(403);
        assertThat(call("POST","/api/v1/reports/lot-progress",Map.of(),token).status()).isEqualTo(403);
        assertThat(call("GET","/api/v1/modules/"+moduleKey+"/content",null,token).body().get("status").asText()).isEqualTo("WORK_IN_PROGRESS");
        // Role changes affect existing JWTs immediately; Dashboard and Reports stay independent.
        assertThat(call("PUT","/api/v1/access-roles/"+code,Map.of("modules",List.of("dashboard")),admin).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/auth/me",null,token).body().path("code").asText()).isEqualTo("ACCESS_CHANGED");token=login(username,"PC");
        assertThat(call("GET","/api/v1/dashboard",null,token).status()).isEqualTo(200);
        for(String type:List.of("lots","styles","stations","processes")){
            assertThat(call("POST","/api/v1/dashboard/filter-options/"+type,Map.of(),token).status()).isEqualTo(200);
            assertThat(call("POST","/api/v1/reports/filter-options/"+type,Map.of(),token).status()).isEqualTo(403);
        }
        assertThat(call("POST","/api/v1/reports/lot-progress",Map.of(),token).status()).isEqualTo(403);
        assertThat(call("GET","/api/v1/reports/style-progress",null,token).status()).isEqualTo(403);
        assertThat(call("PUT","/api/v1/access-roles/"+code,Map.of("modules",List.of("reports")),admin).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/auth/me",null,token).body().path("code").asText()).isEqualTo("ACCESS_CHANGED");token=login(username,"PC");
        for(String type:List.of("lots","styles","stations","processes")){
            assertThat(call("POST","/api/v1/dashboard/filter-options/"+type,Map.of(),token).status()).isEqualTo(403);
            assertThat(call("POST","/api/v1/reports/filter-options/"+type,Map.of(),token).status()).isEqualTo(200);
        }
        assertThat(call("GET","/api/v1/processes",null,token).status()).isEqualTo(403);
        assertThat(call("GET","/api/v1/modules/"+moduleKey+"/content",null,token).status()).isEqualTo(403);
        assertThat(call("DELETE","/api/v1/access-roles/"+code,null,admin).status()).isEqualTo(409);
        // Storage form lookups work without access to Process or Tag Management.
        assertThat(call("PUT","/api/v1/access-roles/"+code,Map.of("modules",List.of("storage")),admin).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/auth/me",null,token).body().path("code").asText()).isEqualTo("ACCESS_CHANGED");token=login(username,"PC");
        assertThat(call("GET","/api/v1/storage-units",null,token).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/nfc-tags",null,token).status()).isEqualTo(403);
        assertThat(call("GET","/api/v1/ui/lookups",null,token).body().has("tags")).isTrue();
        String uid="ROLE-STORE-"+suffix;
        assertThat(call("POST","/api/v1/nfc-tags",Map.of("name",uid,"uid",uid),admin).status()).isEqualTo(200);
        assertThat(call("POST","/api/v1/storage-units",Map.of("code","ALLOW-"+suffix,"name","Shared unit","nfcUid",uid),token).status()).isEqualTo(200);
        // USERS lookup supplies dynamic role choices without the ROLES administration module.
        assertThat(call("PUT","/api/v1/access-roles/"+code,Map.of("modules",List.of("users")),admin).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/auth/me",null,token).body().path("code").asText()).isEqualTo("ACCESS_CHANGED");token=login(username,"PC");
        assertThat(call("GET","/api/v1/access-roles/options",null,token).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/access-roles",null,token).status()).isEqualTo(403);
        // A module with no grants still permits login/me, but no application data.
        assertThat(call("PUT","/api/v1/access-roles/"+code,Map.of("modules",List.of()),admin).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/auth/me",null,token).body().path("code").asText()).isEqualTo("ACCESS_CHANGED");token=login(username,"PC");
        assertThat(call("GET","/api/v1/auth/me",null,token).body().get("modules").size()).isZero();
        assertThat(call("GET","/api/v1/ui/lookups",null,token).status()).isEqualTo(403);
        // Style Configurator creates atomically and sees only its own records, including drafts.
        String author="author-"+suffix,otherAuthor="other-author-"+suffix;
        for(String name:List.of(author,otherAuthor))assertThat(call("POST","/api/v1/users",Map.of("username",name,"displayName",name,"initialPassword","1234","role","STYLE_CONFIGURATOR"),admin).status()).isEqualTo(200);
        String authorToken=login(author,"PC"),otherToken=login(otherAuthor,"PC");
        assertThat(call("GET","/api/v1/ui/lookups",null,authorToken).body().get("processes").get("items").size()).isGreaterThanOrEqualTo(2);
        assertThat(call("GET","/api/v1/processes",null,authorToken).status()).isEqualTo(200);
        Reply style=call("POST","/api/v1/styles",Map.of("styleNumber","OWN-"+suffix,"description","Own","processIds",List.of(process.toString())),authorToken);
        assertThat(style.status()).as(style.body().toString()).isEqualTo(200);String styleId=style.body().get("id").asText();
        assertThat(call("GET","/api/v1/styles",null,authorToken).body().get("items").size()).isEqualTo(1);
        assertThat(call("GET","/api/v1/styles/"+styleId+"/derived-route",null,authorToken).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/styles",null,otherToken).body().get("items").size()).isZero();
        assertThat(call("GET","/api/v1/styles/"+styleId,null,otherToken).status()).isEqualTo(403);
        assertThat(call("GET","/api/v1/styles/"+styleId+"/derived-route",null,otherToken).status()).isEqualTo(403);
        assertThat(call("PUT","/api/v1/styles/"+styleId+"/processes",List.of(outside.toString()),authorToken).status()).isEqualTo(403);
        assertThat(call("POST","/api/v1/styles/"+styleId+"/release",null,otherToken).status()).isEqualTo(403);
        assertThat(call("POST","/api/v1/styles/"+styleId+"/release",null,authorToken).status()).isEqualTo(200);
        assertThat(call("POST","/api/v1/styles",Map.of("styleNumber","EMPTY-"+suffix),authorToken).status()).isEqualTo(400);
        // Configurators may return to an earlier station in a later route visit.
        UUID sameStationProcess=UUID.randomUUID();jdbc.update("insert into processes(id,code,name,station_id) values (?,?,?,?)",sameStationProcess,"SECOND-"+suffix,"Second",station);
        assertThat(call("POST","/api/v1/styles",Map.of("styleNumber","RETURN-"+suffix,"processIds",List.of(process.toString(),outside.toString(),sameStationProcess.toString())),authorToken).status()).isEqualTo(200);
        UUID returnedStyle=jdbc.queryForObject("select id from styles where style_number=?",UUID.class,"RETURN-"+suffix);
        Reply returnedRoute=call("GET","/api/v1/styles/"+returnedStyle+"/derived-route",null,authorToken);
        assertThat(returnedRoute.status()).as(returnedRoute.body().toString()).isEqualTo(200);
        assertThat(returnedRoute.body().size()).isEqualTo(3);
        assertThat(call("PUT","/api/v1/users/"+userId+"/roles",Map.of("role","PROCESS_MANAGER"),admin).status()).isEqualTo(200);
        assertThat(call("DELETE","/api/v1/access-roles/"+code,null,admin).status()).isEqualTo(200);
        assertThat(call("PUT","/api/v1/users/"+userId+"/roles",Map.of("role",code),admin).status()).isEqualTo(404);
        assertThat(call("GET","/api/v1/auth/me",null,token).status()).isEqualTo(401);
    }

    @Test void v6PreservesStationZeroUsersAndReplacesTheirAccess(){
        String schema="role_upgrade_"+UUID.randomUUID().toString().replace("-","");
        var source=new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword());
        var before=Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).target("5").load();before.migrate();
        var upgradeJdbc=new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl()+"&currentSchema="+schema,postgres.getUsername(),postgres.getPassword()));
        UUID user=UUID.randomUUID(),oldRole=upgradeJdbc.queryForObject("select id from roles where code='STATION_0'",UUID.class);
        upgradeJdbc.update("insert into users(id,username,display_name,password_hash) values (?,'station-zero','Station zero','test')",user);
        upgradeJdbc.update("insert into user_roles values (?,?)",user,oldRole);
        Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).load().migrate();
        assertThat(upgradeJdbc.queryForObject("select role_id from user_roles where user_id=?",UUID.class,user)).isEqualTo(oldRole);
        assertThat(upgradeJdbc.queryForObject("select code from roles where id=?",String.class,oldRole)).isEqualTo("STYLE_CONFIGURATOR");
        assertThat(upgradeJdbc.queryForList("select module_key from role_modules where role_id=?",String.class,oldRole))
            .containsExactlyInAnyOrder("newstyle","lots","process","tags","storage","trolleys");
        assertThat(upgradeJdbc.queryForObject("select initial_password_expires_at is null from users where id=?",Boolean.class,user)).isTrue();
        assertThat(upgradeJdbc.queryForList("select permission from role_permissions where role_id=?",String.class,oldRole))
            .containsExactlyInAnyOrder("READ","CONFIGURE");
        assertThat(upgradeJdbc.queryForObject("select pad_access from roles where id=?",Boolean.class,oldRole)).isTrue();
        assertThat(upgradeJdbc.queryForObject("select pc_access from roles where code='SUPERVISOR'",Boolean.class)).isTrue();
        assertThat(upgradeJdbc.queryForObject("select count(*) from roles where built_in",Integer.class)).isEqualTo(7);
    }

    @Test void corsPreflightAndActualResponsesAreHandledBeforeAuthentication()throws Exception{
        var client=HttpClient.newHttpClient();
        for(String path:List.of("/api/v1/auth/login","/api/v1/processes","/api/v1/access-roles/NW")){
            var request=HttpRequest.newBuilder(URI.create("http://localhost:"+port+path))
                .header("Origin","http://localhost:8080")
                .header("Access-Control-Request-Method","PUT")
                .header("Access-Control-Request-Headers","authorization,content-type")
                .method("OPTIONS",HttpRequest.BodyPublishers.noBody()).build();
            var response=client.send(request,HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(path).isEqualTo(200);
            assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).contains("http://localhost:8080");
            assertThat(response.headers().firstValue("Access-Control-Allow-Methods").orElse("")).contains("PUT");
            assertThat(response.headers().firstValue("Access-Control-Allow-Headers").orElse("").toLowerCase()).contains("authorization","content-type");
        }
        var forbidden=HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/v1/processes"))
            .header("Origin","http://untrusted.example").header("Access-Control-Request-Method","GET")
            .method("OPTIONS",HttpRequest.BodyPublishers.noBody()).build();
        var blocked=client.send(forbidden,HttpResponse.BodyHandlers.ofString());
        assertThat(blocked.statusCode()).isEqualTo(403);assertThat(blocked.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        // Cross-origin real requests retain authentication and authorization, with readable errors.
        var unauthenticated=HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/v1/processes"))
            .header("Origin","http://localhost:8080").GET().build();
        var denied=client.send(unauthenticated,HttpResponse.BodyHandlers.ofString());
        assertThat(denied.statusCode()).isEqualTo(401);
        assertThat(denied.headers().firstValue("Access-Control-Allow-Origin")).contains("http://localhost:8080");
        var authenticated=HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/v1/processes"))
            .header("Origin","http://localhost:8080").header("Authorization","Bearer "+login("admin","PC")).GET().build();
        var allowed=client.send(authenticated,HttpResponse.BodyHandlers.ofString());
        assertThat(allowed.statusCode()).isEqualTo(200);
        assertThat(allowed.headers().firstValue("Access-Control-Allow-Origin")).contains("http://localhost:8080");
    }

    @Test void configurationFieldsAssignmentsPermissionsAndChannels()throws Exception{
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString().substring(0,8);
        String processUid="P-"+suffix,deviceUid="D-"+suffix,storageUid="S-"+suffix;
        for(String uid:List.of(processUid,deviceUid,storageUid))assertThat(call("POST","/api/v1/nfc-tags",Map.of("name","Friendly "+uid,"uid",uid),admin).status()).isEqualTo(200);
        assertThat(call("POST","/api/v1/nfc-tags",Map.of("name",("Friendly "+processUid).toUpperCase(Locale.ROOT),"uid","EXTRA-"+suffix),admin).status()).isEqualTo(409);
        String stepDescription="D".repeat(2000);
        var payload=new LinkedHashMap<String,Object>();payload.put("code","P-"+suffix);payload.put("name","Preparation");payload.put("description",stepDescription);payload.put("targetDurationSeconds",900);payload.put("stationReference","REF-"+suffix);payload.put("nfcMode","PROCESS");payload.put("nfcUid",processUid);payload.put("devices",List.of());
        Reply process=call("POST","/api/v1/processes",payload,admin);
        assertThat(process.status()).as(process.body().toString()).isEqualTo(200);
        assertThat(process.body().get("description").asText()).hasSize(2000);
        assertThat(process.body().get("target_duration_seconds").asInt()).isEqualTo(900);
        String station=process.body().get("station_id").asText(),processId=process.body().get("id").asText();
        payload.put("code","D-"+suffix);payload.put("name","Washing");payload.put("description","Washing instructions");payload.put("targetDurationSeconds",1200);payload.put("nfcMode","DEVICES");payload.remove("nfcUid");payload.put("devices",List.of(Map.of("name","Washer","description","Device description","type","WASHER","nfcUid",deviceUid)));
        Reply deviceProcess=call("POST","/api/v1/processes",payload,admin);
        assertThat(deviceProcess.status()).as(deviceProcess.body().toString()).isEqualTo(200);
        assertThat(deviceProcess.body().get("station_id").asText()).isEqualTo(station);
        assertThat(deviceProcess.body().get("devices").get(0).get("description").asText()).isEqualTo("Device description");
        Reply storage=call("POST","/api/v1/storage-units",Map.of("stationReference","ref-"+suffix,"code","STORE-"+suffix,"name","Storage","description","Area description","nfcUid",storageUid),admin);
        assertThat(storage.status()).as(storage.body().toString()).isEqualTo(200);
        assertThat(storage.body().has("station_id")).isFalse();
        assertThat(storage.body().get("nfc_uid").asText()).isEqualTo(storageUid.toUpperCase(Locale.ROOT));
        assertThat(call("POST","/api/v1/storage-units",Map.of("stationReference","OTHER-AREA-"+suffix,"code","store-"+suffix,"name","Duplicate","nfcUid",storageUid),admin).status()).isEqualTo(409);
        assertThat(call("GET","/api/v1/processes",null,admin).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/storage-units",null,admin).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/machines",null,admin).status()).isEqualTo(200);
        payload.put("code","DUP-"+suffix);
        assertThat(call("POST","/api/v1/processes",payload,admin).status()).isEqualTo(409);
        String otherStation=UUID.randomUUID().toString();jdbc.update("insert into stations(id,code,name) values (?::uuid,?,?)",otherStation,"OTHER-"+suffix,"Other");
        UUID otherProcess=UUID.randomUUID();jdbc.update("insert into processes(id,code,name,station_id) values (?,?,?,?::uuid)",otherProcess,"OTHER-P-"+suffix,"Other process",otherStation);
        var assignments=List.of(Map.of("processId",processId,"activeOnShift",true),Map.of("processId",otherProcess.toString(),"activeOnShift",true));
        String username="pm-"+suffix;
        Reply user=call("POST","/api/v1/users",Map.of("username",username,"displayName","Process manager","initialPassword","1234","role","PROCESS_MANAGER","processAssignments",assignments),admin);
        assertThat(user.status()).as(user.body().toString()).isEqualTo(200);assertThat(user.body().get("processAssignments").size()).isEqualTo(2);
        String pm=login(username,"PAD");
        Reply own=call("GET","/api/v1/stations",null,pm);assertThat(own.status()).isEqualTo(200);assertThat(own.body().get("items").size()).isEqualTo(2);
        assertThat(call("GET","/api/v1/users",null,pm).status()).isEqualTo(403);
        assertThat(call("GET","/api/v1/access-roles",null,admin).body().get("items").size()).isEqualTo(7);
        assertThat(call("POST","/api/v1/access-roles",Map.of("code","CUSTOM"),admin).status()).isEqualTo(400);
        Reply supervisor=call("POST","/api/v1/users",Map.of("username","sup-"+suffix,"displayName","Supervisor","initialPassword","1234","role","SUPERVISOR"),admin);
        assertThat(supervisor.status()).isEqualTo(200);
        assertThat(call("POST","/api/v1/auth/login",Map.of("username","sup-"+suffix,"password","1234","clientType","PC"),null).status()).isEqualTo(200);
        String sup=login("sup-"+suffix,"PAD");assertThat(call("GET","/api/v1/stations/"+station,null,sup).status()).isEqualTo(403);
        assertThat(call("GET","/api/v1/stations/%"+Integer.toHexString(station.charAt(0))+station.substring(1),null,sup).status()).isEqualTo(403);
        // Role permission edits invalidate existing sessions; new login loads the current grants.
        var permissions=Set.of("OPERATE","QC","REPORTS","TRANSPORT","READ");
        try {
            assertThat(call("PUT","/api/v1/access-roles/PROCESS_MANAGER",Map.of("pcAccess",true,"padAccess",true,"permissions",List.of("READ")),admin).status()).isEqualTo(200);
            assertThat(call("GET","/api/v1/dashboard",null,pm).body().path("code").asText()).isEqualTo("ACCESS_CHANGED");
            pm=login(username,"PAD");
            assertThat(call("GET","/api/v1/dashboard",null,pm).status()).isEqualTo(403);
        } finally {
            assertThat(call("PUT","/api/v1/access-roles/PROCESS_MANAGER",Map.of("pcAccess",true,"padAccess",true,"permissions",permissions),admin).status()).isEqualTo(200);
        }
        assertThat(call("GET","/api/v1/dashboard",null,pm).status()).isEqualTo(401);
        pm=login(username,"PAD");
        assertThat(call("GET","/api/v1/dashboard",null,pm).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/sync/bootstrap",null,pm).body().get("processAssignments").size()).isEqualTo(2);
        assertThat(call("GET","/api/v1/sync/changes?since=2020-01-01T00:00:00Z",null,pm).status()).isEqualTo(200);
        assertThat(call("POST","/api/v1/nfc/resolve",Map.of("uid",deviceUid),pm).status()).isEqualTo(403);
        assertThat(call("POST","/api/v1/users",Map.of("username","top-"+suffix,"displayName","Top manager","initialPassword","1234","role","TOP_MANAGER"),admin).status()).isEqualTo(200);
        assertThat(call("POST","/api/v1/auth/login",Map.of("username","top-"+suffix,"password","1234","clientType","PAD"),null).status()).isEqualTo(403);
        String top=login("top-"+suffix,"PC");
        assertThat(call("POST","/api/v1/styles",Map.of("styleNumber","FORBIDDEN","description",""),top).status()).isEqualTo(403);
        String pcManager=login(username,"PC");
        assertThat(call("POST","/api/v1/nfc/resolve",Map.of("uid",processUid),pcManager).status()).isEqualTo(403);
        // Every advertised REST operation has an importable Postman request.
        var collection=json.readTree(Files.readString(Path.of("docs/postman/NW_Track.postman_collection.json")));
        List<String> examples=new ArrayList<>();
        for(var f:collection.get("item"))for(var item:f.get("item")){assertThat(item.has("event")).isFalse();assertThat(item.get("request").get("url").isObject()).isTrue();examples.add(item.get("request").get("method").asText()+" "+(item.get("request").get("url").isTextual()?item.get("request").get("url").asText():item.get("request").get("url").get("raw").asText()).replace("{{baseUrl}}","").split("\\?")[0].replaceAll("\\{\\{[^}]+}}","example"));}
        Reply spec=call("GET","/v3/api-docs",null,null);assertThat(spec.status()).as(spec.body().toString()).isEqualTo(200);
        var paths=spec.body().get("paths").fields();
        while(paths.hasNext()){
            var path=paths.next();if(!path.getKey().startsWith("/api/v1"))continue;
            var methods=path.getValue().fieldNames();while(methods.hasNext()){
                String method=methods.next();if(!Set.of("get","post","put","patch","delete").contains(method))continue;
                String pattern=method.toUpperCase()+" "+path.getKey().replaceAll("\\{[^}]+}","[^/]+");
                assertThat(examples.stream().anyMatch(example->example.matches(pattern))).as("Missing Postman request: "+method+" "+path.getKey()).isTrue();
            }
        }
    }

    @Test void finalQualityRequiresBalancedCountsRemarksAndClosesWithoutRescan(){
        String suffix=UUID.randomUUID().toString().substring(0,8);UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class);
        UUID station=UUID.randomUUID(),process=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,?)",station,"Q-"+suffix,"Quality");
        jdbc.update("insert into processes(id,code,name,station_id,quality,nfc_mode) values (?,?,?, ?,true,'DEVICES')",process,"Q-"+suffix,"Final quality",station);
        UUID device=UUID.randomUUID();jdbc.update("insert into machines(id,station_id,process_id,name,machine_type) values (?,?,?,?,?)",device,station,process,"Inspection device","QC");
        nfc.registerAndAssign("Q-TAG-"+suffix,"MACHINE",device,actor,"Test");
        UUID otherProcess=UUID.randomUUID(),otherDevice=UUID.randomUUID();
        jdbc.update("insert into processes(id,code,name,station_id,nfc_mode) values (?,?,?,?,'DEVICES')",otherProcess,"OTHER-Q-"+suffix,"Other process",station);
        jdbc.update("insert into machines(id,station_id,process_id,name,machine_type) values (?,?,?,?,?)",otherDevice,station,otherProcess,"Other device","QC");
        nfc.registerAndAssign("OTHER-Q-TAG-"+suffix,"MACHINE",otherDevice,actor,"Test");
        UUID style=production.createStyle("QSTYLE-"+suffix,"QC",actor);production.setProcesses(style,List.of(process));production.release(style);
        UUID lot=production.createLot(style,10,actor);
        UUID visit=jdbc.queryForObject("select id from station_visits where lot_id=?",UUID.class,lot),execution=jdbc.queryForObject("select id from process_executions where station_visit_id=?",UUID.class,visit);
        jdbc.update("update station_visits set status='RECEIVED' where id=?",visit);
        assertThatThrownBy(()->machines.transition(execution,"start",null,null,List.of("Q-TAG-"+suffix,"Q-TAG-"+suffix),actor)).hasMessageContaining("exactly one");
        assertThatThrownBy(()->machines.transition(execution,"start",null,null,List.of("OTHER-Q-TAG-"+suffix),actor)).hasMessageContaining("does not belong");
        machines.transition(execution,"start",null,null,List.of("Q-TAG-"+suffix),actor);
        assertThatThrownBy(()->machines.transition(execution,"complete",null,null,List.of(),actor)).hasMessageContaining("passedQuantity");
        assertThatThrownBy(()->machines.completeQuality(execution,7,2,"Rejects",actor)).hasMessageContaining("Lot quantity");
        assertThatThrownBy(()->machines.completeQuality(execution,8,2,"",actor)).hasMessageContaining("Remarks");
        assertThat(jdbc.queryForObject("select status from process_executions where id=?",String.class,execution)).isEqualTo("IN_PROGRESS");
        machines.completeQuality(execution,8,2,"Two damaged pieces; rework tracked separately",actor);
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,lot)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select rejected_quantity from qc_inspections where lot_id=?",Integer.class,lot)).isEqualTo(2);
        assertThat(jdbc.queryForObject("select status from machines where id=?",String.class,device)).isEqualTo("AVAILABLE");
        UUID unspecified=production.createLot(style,null,actor);
        UUID optionalVisit=jdbc.queryForObject("select id from station_visits where lot_id=?",UUID.class,unspecified);
        UUID optionalExecution=jdbc.queryForObject("select id from process_executions where station_visit_id=?",UUID.class,optionalVisit);
        jdbc.update("update station_visits set status='RECEIVED' where id=?",optionalVisit);
        machines.transition(optionalExecution,"start",null,null,List.of("Q-TAG-"+suffix),actor);
        machines.completeQuality(optionalExecution,4,1,"One damaged piece",actor);
        assertThat(jdbc.queryForObject("select quantity from lots where id=?",Integer.class,unspecified)).isEqualTo(5);
        assertThat(jdbc.queryForObject("select original_quantity is null from lots where id=?",Boolean.class,unspecified)).isTrue();
    }

    @Test void offlineEventsEnforceScansAndCommitIdempotently()throws Exception{
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString().substring(0,8),uid="OFF-"+suffix.toUpperCase();
        assertThat(call("POST","/api/v1/nfc-tags",Map.of("name","Offline process","uid",uid),admin).status()).isEqualTo(200);

        Reply process=call("POST","/api/v1/processes",Map.of("code","OFF-"+suffix,"name","Offline work","stationReference","OFF-"+suffix,"nfcMode","PROCESS","nfcUid",uid,"quality",false),admin);
        assertThat(process.status()).as(process.body().toString()).isEqualTo(200);
        UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class),processId=UUID.fromString(process.body().get("id").asText());
        UUID style=production.createStyle("OFF-"+suffix,"No final QC",actor);production.setProcesses(style,List.of(processId));production.release(style);
        UUID lot=production.createLot(style,5,actor),visit=jdbc.queryForObject("select id from station_visits where lot_id=?",UUID.class,lot),execution=jdbc.queryForObject("select id from process_executions where station_visit_id=?",UUID.class,visit);
        jdbc.update("update station_visits set status='RECEIVED' where id=?",visit);
        var event=new LinkedHashMap<String,Object>();event.put("id",UUID.randomUUID().toString());event.put("aggregateType","PROCESS_EXECUTION");event.put("aggregateId",execution.toString());event.put("eventType","PROCESS_START");event.put("occurredAt","2026-11-03T00:00:00Z");
        Reply missingScan=call("POST","/api/v1/sync/events",Map.of("deviceId","pad-test","events",List.of(event)),admin);
        assertThat(missingScan.status()).as(missingScan.body().toString()).isEqualTo(200);assertThat(missingScan.body().get(0).get("outcome").asText()).isEqualTo("REJECTED");
        assertThat(jdbc.queryForObject("select status from process_executions where id=?",String.class,execution)).isEqualTo("PENDING");
        event.put("id",UUID.randomUUID().toString());event.put("processNfcUid",uid.toLowerCase());
        var batch=Map.of("deviceId","pad-test","events",List.of(event));
        Reply start=call("POST","/api/v1/sync/events",batch,admin);assertThat(start.status()).as(start.body().toString()).isEqualTo(200);assertThat(start.body().get(0).get("outcome").asText()).isEqualTo("APPLIED");
        Reply replay=call("POST","/api/v1/sync/events",batch,admin);assertThat(replay.status()).isEqualTo(200);assertThat(replay.body().get(0).get("detail").asText()).isEqualTo("duplicate");
        event.put("reason","Changed payload");assertThat(call("POST","/api/v1/sync/events",batch,admin).status()).isEqualTo(409);
        event.put("id",UUID.randomUUID().toString());event.put("eventType","PROCESS_COMPLETE");event.remove("processNfcUid");
        Reply done=call("POST","/api/v1/sync/events",batch,admin);assertThat(done.status()).as(done.body().toString()).isEqualTo(200);assertThat(done.body().get(0).get("outcome").asText()).isEqualTo("APPLIED");
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,lot)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select count(*) from process_state_events where process_execution_id=?",Integer.class,execution)).isEqualTo(2);
    }

    @Test void mockOnlyCrudUsesProcessAssignmentsAndIndependentTagLifecycle()throws Exception{
        String admin=login("admin","PC"),suffix=UUID.randomUUID().toString().substring(0,8);
        String[] uids={"MOCK-P-"+suffix,"MOCK-D1-"+suffix,"MOCK-D2-"+suffix,"MOCK-S-"+suffix};
        List<String> tags=new ArrayList<>();
        for(String uid:uids){
            Reply tag=call("POST","/api/v1/nfc-tags",Map.of("tagName","Mock "+uid,"tagId",uid),admin);
            assertThat(tag.status()).as(tag.body().toString()).isEqualTo(200);
            assertThat(tag.body().get("status").asText()).isEqualTo("ACTIVE");assertThat(tag.body().get("assigned").asBoolean()).isFalse();tags.add(tag.body().get("id").asText());
        }


        var processBody=new LinkedHashMap<String,Object>();processBody.put("name","Mock process "+suffix);processBody.put("description","Mock description");processBody.put("stationNumber","MOCK-"+suffix);processBody.put("mode","process");processBody.put("processTag",uids[0]);processBody.put("deviceCount",0);
        Reply process=call("POST","/api/v1/processes",processBody,admin);assertThat(process.status()).as(process.body().toString()).isEqualTo(200);
        String processId=process.body().get("id").asText(),code=process.body().get("code").asText(),oldStation=process.body().get("station_id").asText();assertThat(code).startsWith("P-");
        String username="mock-user-"+suffix;
        Reply user=call("POST","/api/v1/users",Map.of("username",username,"displayName","Mock user","initialPassword","1234","role","PROCESS_MANAGER","processAssignments",List.of(Map.of("processId",processId,"activeOnShift",true))),admin);
        assertThat(user.status()).as(user.body().toString()).isEqualTo(200);String userId=user.body().get("id").asText();
        assertThat(user.body().has("stations")).isFalse();
        Reply token=call("POST","/api/v1/auth/login",Map.of("username",username,"password","1234","clientType","PAD"),null);assertThat(token.status()).isEqualTo(200);
        assertThat(token.body().get("processAssignments").get(0).get("stationId").asText()).isEqualTo(oldStation);String pm=token.body().get("accessToken").asText();
        Reply changedPin=call("POST","/api/v1/auth/change-password",Map.of("currentPassword","1234","newPassword","5678"),pm);
        assertThat(changedPin.status()).isEqualTo(200);
        pm=changedPin.body().path("authentication").path("accessToken").asText();
        processBody.put("stationNumber","MOVED-"+suffix);processBody.put("name","Edited mock process");

        Reply moved=call("PUT","/api/v1/processes/"+processId,processBody,admin);assertThat(moved.status()).as(moved.body().toString()).isEqualTo(200);
        assertThat(moved.body().get("code").asText()).isEqualTo(code);String station=moved.body().get("station_id").asText();assertThat(station).isNotEqualTo(oldStation);
        Reply me=call("GET","/api/v1/auth/me",null,pm);assertThat(me.body().get("processAssignments").get(0).get("stationNumber").asText()).isEqualTo("MOVED-"+suffix);
        assertThat(call("GET","/api/v1/stations/"+oldStation,null,pm).status()).isEqualTo(403);
        var devices=List.of(Map.of("name","Device 1","tag",uids[1]),Map.of("name","Device 2","description","Second device","tag",uids[2]));
        var deviceBody=new LinkedHashMap<String,Object>();deviceBody.put("name","Mock devices");deviceBody.put("stationNumber","moved-"+suffix);deviceBody.put("mode","devices");deviceBody.put("deviceCount",3);deviceBody.put("devices",devices);
        assertThat(call("POST","/api/v1/processes",deviceBody,admin).status()).isEqualTo(400);
        deviceBody.put("deviceCount",2);Reply deviceProcess=call("POST","/api/v1/processes",deviceBody,admin);assertThat(deviceProcess.status()).as(deviceProcess.body().toString()).isEqualTo(200);
        assertThat(deviceProcess.body().get("deviceCount").asInt()).isEqualTo(2);assertThat(deviceProcess.body().get("station_id").asText()).isEqualTo(station);assertThat(deviceProcess.body().get("devices").get(0).get("type").asText()).isEqualTo("GENERAL");
        String deviceProcessId=deviceProcess.body().get("id").asText();
        var assigned=List.of(Map.of("processId",processId,"activeOnShift",true),Map.of("processId",deviceProcessId,"activeOnShift",false));
        assertThat(call("PUT","/api/v1/users/"+userId+"/assignments",Map.of("processAssignments",assigned),admin).status()).isEqualTo(200);
        assertThat(call("POST","/api/v1/nfc/resolve",Map.of("uid",uids[1]),pm).status()).isEqualTo(200); // Assignment itself grants access; shift flags are compatibility-only.
        assigned=List.of(Map.of("processId",processId,"activeOnShift",true),Map.of("processId",deviceProcessId,"activeOnShift",true));
        assertThat(call("PUT","/api/v1/users/"+userId+"/assignments",Map.of("processAssignments",assigned),admin).status()).isEqualTo(200);
        Reply scan=call("POST","/api/v1/nfc/resolve",Map.of("uid",uids[1]),pm);assertThat(scan.status()).as(scan.body().toString()).isEqualTo(200);assertThat(scan.body().get("processId").asText()).isEqualTo(deviceProcessId);assertThat(scan.body().get("stationId").asText()).isEqualTo(station);
        assertThat(scan.body().get("processAssignments").size()).isEqualTo(1);
        notifications.stationEvent(UUID.fromString(station),"PROCESS_ASSIGNMENT_TEST",Map.of("stationId",station));
        assertThat(jdbc.queryForObject("select count(*) from notifications where recipient_user_id=?::uuid and event_type='PROCESS_ASSIGNMENT_TEST'",Integer.class,userId)).isEqualTo(1);
        assertThat(call("DELETE","/api/v1/nfc-tags/"+tags.get(1),null,admin).status()).isEqualTo(409);
        var areaBody=new LinkedHashMap<String,Object>();areaBody.put("code","MOCK-STORE-"+suffix);areaBody.put("name","MOCK-STORE-"+suffix);areaBody.put("description","Mock storage");areaBody.put("stationNumber","MOVED-"+suffix);areaBody.put("nfcUid",uids[3]);
        Reply area=call("POST","/api/v1/storage-units",areaBody,admin);assertThat(area.status()).as(area.body().toString()).isEqualTo(200);assertThat(area.body().get("name").asText()).isEqualTo("MOCK-STORE-"+suffix);assertThat(area.body().has("station_id")).isFalse();
        String areaId=area.body().get("id").asText();areaBody.put("description","Updated storage");areaBody.remove("nfcUid");areaBody.put("tagId",tags.get(3));
        assertThat(call("PUT","/api/v1/storage-units/"+areaId,areaBody,admin).status()).isEqualTo(200);
        assertThat(call("DELETE","/api/v1/storage-units/"+areaId,null,admin).status()).isEqualTo(200);
        assertThat(call("DELETE","/api/v1/nfc-assignments/"+tags.get(3),Map.of("reason","Retired unit"),admin).status()).isEqualTo(200);
        Reply unassigned=call("GET","/api/v1/nfc-tags/"+tags.get(3),null,admin);assertThat(unassigned.body().get("status").asText()).isEqualTo("ACTIVE");assertThat(unassigned.body().get("assigned").asBoolean()).isFalse();
        assertThat(call("DELETE","/api/v1/nfc-tags/"+tags.get(3),null,admin).body().get("status").asText()).isEqualTo("DELETED");
        assertThat(call("POST","/api/v1/processes",Map.of("name","Deleted tag rejected","stationNumber","ORPHAN-"+suffix,"nfcMode","PROCESS","nfcUid",uids[3]),admin).status()).isEqualTo(404);
        assertThat(jdbc.queryForObject("select count(*) from stations where code=?",Integer.class,"ORPHAN-"+suffix)).isZero();
        assertThat(call("GET","/api/v1/nfc-tags/statuses",null,admin).body().get("items").size()).isEqualTo(2);
        Reply available=call("GET","/api/v1/nfc-tags?status=ACTIVE&assigned=false",null,admin);for(var tag:available.body().get("items"))assertThat(tag.get("id").asText()).isNotEqualTo(tags.get(3));
        assertThat(call("PATCH","/api/v1/nfc-tags/"+tags.get(3)+"/status",Map.of("status","ACTIVE"),admin).body().get("status").asText()).isEqualTo("ACTIVE");
        String deviceId=deviceProcess.body().get("devices").get(0).get("id").asText();
        assertThat(call("PUT","/api/v1/machines/"+deviceId,Map.of("processId",deviceProcessId,"name","Device renamed","nfcUid",uids[1]),admin).status()).isEqualTo(200);
        assertThat(call("DELETE","/api/v1/machines/"+deviceId,null,admin).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/processes/"+deviceProcessId,null,admin).body().get("deviceCount").asInt()).isEqualTo(1);
        assertThat(call("DELETE","/api/v1/processes/"+deviceProcessId,null,admin).status()).isEqualTo(200);
        assertThat(call("GET","/api/v1/nfc-tags/"+tags.get(2),null,admin).body().get("assigned").asBoolean()).isFalse();
        assertThat(call("PUT","/api/v1/users/"+userId,Map.of("username",username,"displayName","Edited user","role","PROCESS_MANAGER","processAssignments",List.of(Map.of("processId",processId,"activeOnShift",true))),admin).status()).isEqualTo(200);
        assertThat(call("DELETE","/api/v1/users/"+userId,null,admin).body().get("enabled").asBoolean()).isFalse();
        assertThat(call("GET","/api/v1/auth/me",null,pm).status()).isEqualTo(401);
        assertThat(jdbc.queryForObject("select to_regclass('public.user_station_assignments') is null",Boolean.class)).isTrue();
    }

    @Test void v23PreservesSpecificAssignmentsAndKeepsShiftFlagsAlwaysOn(){
        String schema="assignment_"+UUID.randomUUID().toString().replace("-","");
        Flyway.configure().dataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword()).schemas(schema).defaultSchema(schema).target("4").load().migrate();
        var ds=new DriverManagerDataSource(postgres.getJdbcUrl()+"&currentSchema="+schema,postgres.getUsername(),postgres.getPassword());JdbcTemplate old=new JdbcTemplate(ds);
        UUID user=UUID.randomUUID(),stationA=UUID.randomUUID(),stationB=UUID.randomUUID(),p1=UUID.randomUUID(),p2=UUID.randomUUID(),p3=UUID.randomUUID();
        old.update("insert into users(id,username,display_name,password_hash) values (?,'shift-user','Shift user','test')",user);
        old.update("insert into stations(id,code,name) values (?,'A','A'),(?,'B','B')",stationA,stationB);
        old.update("insert into processes(id,code,name,station_id) values (?,'P1','P1',?),(?,'P2','P2',?),(?,'P3','P3',?)",p1,stationA,p2,stationA,p3,stationB);
        old.update("insert into user_station_assignments(user_id,station_id,active_on_shift) values (?,?,true),(?,?,false)",user,stationA,user,stationB);
        for(UUID process:List.of(p1,p2,p3))old.update("insert into user_process_assignments(user_id,process_id) values (?,?)",user,process);
        old.update("insert into nfc_tags(id,uid,name,active,enabled) values (?,'ACTIVE-UID','Active tag',false,true),(?,'DELETED-UID','Deleted tag',false,false)",UUID.randomUUID(),UUID.randomUUID());
        Flyway.configure().dataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword()).schemas(schema).defaultSchema(schema).load().migrate();
        assertThat(old.queryForObject("select count(*) from user_process_assignments where active_on_shift",Integer.class)).isEqualTo(3);
        assertThat(old.queryForObject("select active_on_shift from user_process_assignments where process_id=?",Boolean.class,p3)).isTrue();
        assertThat(old.queryForObject("select count(*) from user_station_grants",Integer.class)).isEqualTo(2);
        assertThat(old.queryForObject("select to_regclass(?) is null",Boolean.class,schema+".user_station_assignments")).isTrue();
        assertThat(old.queryForObject("select status from nfc_tags where uid='ACTIVE-UID'",String.class)).isEqualTo("ACTIVE");
        assertThat(old.queryForObject("select status from nfc_tags where uid='DELETED-UID'",String.class)).isEqualTo("DELETED");
    }

    @Test void upgradesLegacyRolesAndKeepsHistoricalReferences(){
        String schema="migration_"+UUID.randomUUID().toString().replace("-","");
        var flyway=Flyway.configure().dataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword()).schemas(schema).defaultSchema(schema).target("3").load();
        flyway.migrate();
        var ds=new DriverManagerDataSource(postgres.getJdbcUrl()+"&currentSchema="+schema,postgres.getUsername(),postgres.getPassword());
        JdbcTemplate legacy=new JdbcTemplate(ds);
        UUID operator=UUID.randomUUID(),display=UUID.randomUUID(),multi=UUID.randomUUID();
        for(UUID id:List.of(operator,display,multi))legacy.update("insert into users(id,username,display_name,password_hash) values (?,?,?,'test')",id,id.toString(),"Legacy");
        legacy.update("insert into user_roles select ?,id from roles where code='OPERATOR'",operator);
        legacy.update("insert into user_roles select ?,id from roles where code='DISPLAY_DEVICE'",display);
        legacy.update("insert into user_roles select ?,id from roles where code in ('ADMIN','OPERATOR')",multi);
        Flyway.configure().dataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword()).schemas(schema).defaultSchema(schema).load().migrate();
        assertThat(legacy.queryForObject("select count(*) from roles",Integer.class)).isEqualTo(7);
        assertThat(legacy.queryForObject("select r.code from roles r join user_roles ur on ur.role_id=r.id where ur.user_id=?",String.class,operator)).isEqualTo("PROCESS_MANAGER");
        assertThat(legacy.queryForObject("select enabled from users where id=?",Boolean.class,display)).isFalse();
        assertThat(legacy.queryForObject("select r.code from roles r join user_roles ur on ur.role_id=r.id where ur.user_id=?",String.class,multi)).isEqualTo("ADMIN_IT");
    }

    @Test void givenDeployedReportsAndDemoMigrationHistoryWhenUpgradingThenChecksumsAndDataArePreserved() throws Exception {
        Path historical=Files.createTempDirectory("nwtrack-deployed-migrations-");
        try {
            try(var migrations=Files.list(Path.of("src/main/resources/db/migration"))) {
                for(Path file:migrations.filter(path->path.getFileName().toString().matches("V([1-9]|10|11|14|17)__.*\\.sql")).toList()) {
                    Files.copy(file,historical.resolve(file.getFileName()));
                }
            }
            for(String file:List.of("V12__reports_and_analysis.sql","V13__demo_role_access.sql")) {
                try(var original=getClass().getResourceAsStream("/db/deployed-v13/"+file)) {
                    Files.copy(Objects.requireNonNull(original),historical.resolve(file));
                }
            }
            for(String deployed:List.of("12","13","14","17")) {
                String schema="deployed_upgrade_"+UUID.randomUUID().toString().replace("-","");
                var source=new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword());
                Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema)
                        .locations("filesystem:"+historical.toAbsolutePath()).target(deployed).load().migrate();
                var old=new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl()+"&currentSchema="+schema,postgres.getUsername(),postgres.getPassword()));
                String historySql="select version,description,script,checksum from flyway_schema_history where version::integer<=? order by installed_rank";
                var before=old.queryForList(historySql,Integer.valueOf(deployed));
                UUID category=old.queryForObject("select id from report_categories where report_key='style-lot-production'",UUID.class);
                old.update("update report_categories set display_name='Existing factory report' where id=?",category);

                var latest=Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).load();
                latest.migrate();
                latest.validate();
                assertThat(old.queryForList(historySql,Integer.valueOf(deployed))).as("Deployed V%s checksums",deployed).isEqualTo(before);
                assertThat(old.queryForObject("select display_name from report_categories where id=?",String.class,category)).isEqualTo("Existing factory report");
                assertThat(old.queryForObject("select count(*) from report_categories",Integer.class)).isEqualTo(8);
                assertThat(old.queryForObject("select checksum from flyway_schema_history where version='12'",Integer.class)).isEqualTo(-227705213);
                assertThat(old.queryForObject("select checksum from flyway_schema_history where version='13'",Integer.class)).isEqualTo(-1287869902);
                assertThat(old.queryForObject("select version from flyway_schema_history where success order by installed_rank desc limit 1",String.class)).isEqualTo("31");
                assertThat(old.queryForObject("select count(*) from flyway_schema_history where version in ('15','16')",Integer.class)).isZero();
                assertThat(old.queryForObject("select pad_access from roles where code='STYLE_CONFIGURATOR'",Boolean.class)).isTrue();
                assertThat(old.queryForList("select module_key from role_modules where role_id=(select id from roles where code='STYLE_CONFIGURATOR')",String.class)).contains("tags","trolleys");
                assertThat(latest.migrate().migrationsExecuted).isZero();
            }
        } finally {
            try(var files=Files.list(historical)) { for(Path file:files.toList()) Files.delete(file); }
            Files.delete(historical);
        }
    }

    @Test void upgradesStationHistoryWithoutChangingAppliedMigrations() throws Exception {
        Path historical=Files.createTempDirectory("nwtrack-station-history-");
        try {
            try(var files=Files.list(Path.of("src/main/resources/db/migration"))) {
                for(Path file:files.filter(path->path.getFileName().toString().matches("V([1-9]|10|11|14)__.*\\.sql")).toList()) Files.copy(file,historical.resolve(file.getFileName()));
            }
            try(var files=Files.list(Path.of("src/main/resources/db/legacy-station-history"))) {
                for(Path file:files.toList()) Files.copy(file,historical.resolve(file.getFileName()));
            }
            String schema="station_history_"+UUID.randomUUID().toString().replace("-","");
            var source=new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword());
            Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).locations("filesystem:"+historical.toAbsolutePath()).target("16").load().migrate();
            var old=new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl()+"&currentSchema="+schema,postgres.getUsername(),postgres.getPassword()));
            var before=old.queryForList("select version,description,script,checksum from flyway_schema_history where version::integer<=16 order by installed_rank");
            old.update("update report_categories set display_name='Existing factory report' where report_key='style-lot-production'");
            var flyway=Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).load();
            LegacyFlywayMigrationStrategy.migrate(flyway);
            assertThat(old.queryForList("select version,description,script,checksum from flyway_schema_history where version::integer<=16 order by installed_rank")).isEqualTo(before);
            assertThat(old.queryForObject("select display_name from report_categories where report_key='style-lot-production'",String.class)).isEqualTo("Existing factory report");
            assertThat(old.queryForObject("select count(*) from flyway_schema_history where version in ('17','18') and success",Integer.class)).isEqualTo(2);
            LegacyFlywayMigrationStrategy.migrate(flyway);
            assertThat(old.queryForObject("select count(*) from flyway_schema_history where version in ('17','18')",Integer.class)).isEqualTo(2);
        } finally {
            try(var files=Files.list(historical)) { for(Path file:files.toList()) Files.delete(file); }
            Files.delete(historical);
        }
    }

    @Test void preservesDeployedReportHistoryWhenApplyingForwardPadAndTagGrants(){
        String schema="station_upgrade_"+UUID.randomUUID().toString().replace("-","");
        var source=new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword());
        Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).target("14").load().migrate();
        var upgraded=new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl()+"&currentSchema="+schema,postgres.getUsername(),postgres.getPassword()));
        assertThat(upgraded.queryForObject("select checksum from flyway_schema_history where version='12'",Integer.class)).isEqualTo(-227705213);
        assertThat(upgraded.queryForObject("select checksum from flyway_schema_history where version='13'",Integer.class)).isEqualTo(-1287869902);
        upgraded.update("update roles set pad_access=false where code='STYLE_CONFIGURATOR'");
        upgraded.update("delete from role_modules where role_id=(select id from roles where code='STYLE_CONFIGURATOR') and module_key in ('tags','trolleys')");
        upgraded.update("insert into app_modules(key,name) values ('factory_custom','Factory custom module')");
        upgraded.update("insert into role_modules(role_id,module_key) select id,'factory_custom' from roles where code='STYLE_CONFIGURATOR'");
        Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).load().migrate();
        assertThat(upgraded.queryForObject("select count(*) from report_categories",Integer.class)).isEqualTo(8);
        assertThat(upgraded.queryForObject("select count(*) from role_modules rm join roles r on r.id=rm.role_id where r.code='STYLE_CONFIGURATOR' and rm.module_key in ('tags','trolleys')",Integer.class)).isEqualTo(2);
        assertThat(upgraded.queryForObject("select pad_access from roles where code='STYLE_CONFIGURATOR'",Boolean.class)).isTrue();
        assertThat(upgraded.queryForObject("select count(*) from role_modules rm join roles r on r.id=rm.role_id where r.code='STYLE_CONFIGURATOR' and rm.module_key='factory_custom'",Integer.class)).isEqualTo(1);
        assertThat(upgraded.queryForObject("select count(*) from flyway_schema_history where version in ('15','16') and success",Integer.class)).isZero();
        assertThat(upgraded.queryForObject("select count(*) from flyway_schema_history where version='18' and success",Integer.class)).isEqualTo(1);
    }

    @Test void migrationsBootstrapAdminAndCreateFrozenLotRoute()throws Exception{
        assertThat(jdbc.queryForObject("select count(*) from flyway_schema_history where success",Integer.class)).isGreaterThanOrEqualTo(2);
        UUID actor=jdbc.queryForObject("select id from users where username='admin'",UUID.class);
        UUID station=givenStationZero(),qcStation=UUID.randomUUID(),p1=UUID.randomUUID(),p2=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name,station_type,is_qc) values (?,'QC','Quality Control','QC',true)",qcStation);
        jdbc.update("insert into processes(id,code,name,station_id) values (?,'P1','Preparation',?)",p1,station);
        jdbc.update("insert into processes(id,code,name,station_id) values (?,'P2','Inspection',?)",p2,qcStation);
        jdbc.update("update processes set nfc_mode='DEVICES' where id=?",p1);jdbc.update("update processes set quality=true where id=?",p2);
        UUID style=production.createStyle("STYLE-IT","integration",actor);
        production.setProcesses(style,List.of(p1,p2));production.release(style);
        UUID lot=production.createLot(style,25,actor);
        UUID pendingLot=production.createLot(style,25,actor);
        assertThat(jdbc.queryForObject("select count(*) from station_visits where lot_id=?",Integer.class,lot)).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from process_executions pe join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=?",Integer.class,lot)).isEqualTo(2);

        UUID trolley=UUID.randomUUID();
        jdbc.update("insert into trolleys(id,code) values (?,'T-IT')",trolley);
        operations.linkTrolley(lot,trolley,actor);
        var firstDispatch=operations.dispatch(lot,actor);
        String otherUser="notification-reader-"+UUID.randomUUID(); UUID otherId=UUID.randomUUID();
        jdbc.update("insert into users(id,username,display_name,password_hash) select ?,?,'Notification reader',password_hash from users where id=?",otherId,otherUser,actor);
        jdbc.update("insert into user_roles(user_id,role_id) select ?,role_id from user_roles where user_id=?",otherId,actor);
        for(UUID recipient:List.of(actor,otherId)) jdbc.update("insert into notifications(id,recipient_user_id,event_type,payload) values (?,?,'INCOMING_LOT',?::jsonb)",UUID.randomUUID(),recipient,json.writeValueAsString(firstDispatch));
        assertThat(((Number)firstDispatch.get("progressPercent")).doubleValue()).isEqualTo(0.0);
        assertThat(firstDispatch.get("completedRouteSteps")).isEqualTo(0L);
        assertThat(firstDispatch.get("totalRouteSteps")).isEqualTo(2L);
        assertThat(firstDispatch.get("currentProcessId")).isEqualTo(p1);
        assertThat(firstDispatch.get("currentStepSequence")).isEqualTo(1);
        assertThat(firstDispatch.get("nextStepSequence")).isEqualTo(2);
        assertThat(firstDispatch.get("nextProcessId")).isEqualTo(p2);
        assertThat(firstDispatch).containsKeys("currentLocationType", "currentLocationId", "createdAt", "completedAt", "version");
        var incoming=incomingAsAdmin(station).items().stream()
                .filter(row->lot.equals(row.get("lot_id"))).findFirst().orElseThrow();
        assertThat(((Number)incoming.get("progress_percent")).doubleValue()).isEqualTo(0.0);
        assertThat(incoming.get("current_process_id")).isEqualTo(p1);
        assertThat(incoming.get("next_step_sequence")).isEqualTo(2);
        assertThat(incoming).containsKeys("current_route_sequence", "current_location_type", "created_at", "completed_at", "destination_station_name");
        UUID firstVisit=jdbc.queryForObject("select sv.id from station_visits sv join lot_route_entries lr on lr.id=sv.lot_route_entry_id where sv.lot_id=? and lr.sequence_no=1",UUID.class,lot);
        UUID firstExecution=jdbc.queryForObject("select id from process_executions where station_visit_id=?",UUID.class,firstVisit);
        UUID firstMachine=UUID.randomUUID();jdbc.update("insert into machines(id,station_id,name,machine_type,process_id) values (?,?,?,?,?)",firstMachine,station,"Washer IT","WASHER",p1);
        nfc.registerAndAssign("MACHINE-P1-IT","MACHINE",firstMachine,actor,"integration test");
        placements.receiveAndPlace(firstVisit,actor,new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,firstExecution,null));
        assertThat(jdbc.queryForObject("select status from trolleys where id=?",String.class,trolley)).isEqualTo("AVAILABLE");
        machines.transition(firstExecution,"start",null,null,List.of("MACHINE-P1-IT"),actor);
        machines.transition(firstExecution,"complete",null,null,List.of("MACHINE-P1-IT"),actor);
        assertThat(jdbc.queryForObject("select status from machines where id=?",String.class,firstMachine)).isEqualTo("AVAILABLE");
        operations.linkTrolley(lot,trolley,actor);
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,lot)).isEqualTo("READY_FOR_DISPATCH");
        var secondDispatch=operations.dispatch(lot,actor);
        assertThat(((Number)secondDispatch.get("progressPercent")).doubleValue()).isEqualTo(50.0);
        assertThat(secondDispatch.get("completedRouteSteps")).isEqualTo(1L);
        assertThat(secondDispatch.get("currentProcessId")).isEqualTo(p2);
        assertThat(secondDispatch.get("currentStepSequence")).isEqualTo(2);
        assertThat(secondDispatch.get("nextStepId")).isNull();
        for(String token:List.of(login("admin","PC"),login(otherUser,"PC"))){
            var page=call("GET","/api/v1/notifications?search="+lot,null,token);
            assertThat(page.status()).as(page.body().toString()).isEqualTo(200);
            var payload=page.body().get("items").get(0).get("payload");
            assertThat(payload.get("destinationStationId").asText()).isEqualTo(qcStation.toString());
            assertThat(payload.get("destinationStation").asText()).isEqualTo("QC");
            assertThat(payload.get("currentProcessId").asText()).isEqualTo(p2.toString());
            assertThat(payload.get("currentStepSequence").asInt()).isEqualTo(2);
        }
        var message=Mockito.mock(SimpMessagingTemplate.class);
        new NotificationService(jdbc,json,message).lotUpdated(lot);
        var sent=ArgumentCaptor.forClass(Object.class);
        Mockito.verify(message,Mockito.times(2)).convertAndSendToUser(ArgumentMatchers.anyString(),ArgumentMatchers.eq("/queue/events"),sent.capture());
        for(Object body:sent.getAllValues()){Map<?,?> payload=(Map<?,?>)body;assertThat(payload.get("destinationStationId")).isEqualTo(qcStation.toString());assertThat(payload.get("destinationStation")).isEqualTo("QC");}
        UUID qcVisit=jdbc.queryForObject("select sv.id from station_visits sv join lot_route_entries lr on lr.id=sv.lot_route_entry_id where sv.lot_id=? and lr.sequence_no=2",UUID.class,lot);
        UUID qcExecution=jdbc.queryForObject("select id from process_executions where station_visit_id=?",UUID.class,qcVisit);
        nfc.registerAndAssign("PROC-P2-IT","PROCESS",p2,actor,"integration test");
        placements.receiveAndPlace(qcVisit,actor,new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,qcExecution,null));
        machines.transition(qcExecution,"start",null,"PROC-P2-IT",List.of(),actor);
        qc.complete(lot,"PASS",25,25,0,null,actor);
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,lot)).isEqualTo("COMPLETED");
        var revision=revisions.revise(style,"updated",List.of(p1,p2),30,"Admin correction",StyleRevisionService.Scope.UNSTARTED,actor,"NW");
        assertThat(revision.affectedLots()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select quantity from lots where id=?",Integer.class,pendingLot)).isEqualTo(30);
        assertThat(jdbc.queryForObject("select original_quantity from lots where id=?",Integer.class,pendingLot)).isEqualTo(25);
    }
    private Reply confirmRemoval(UUID lot,UUID resource,String token)throws Exception{
        var state=call("GET","/api/v1/lots/"+lot+"/administration",null,token);
        assertThat(state.status()).as(state.body().toString()).isEqualTo(200);
        return call("POST","/api/v1/lots/"+lot+"/confirm-removal",Map.of("resourceIds",List.of(resource),"version",state.body().path("lotVersion").asLong(),"reason","Garments physically removed"),token);
    }
    private Reply resumeProduction(UUID lot,String token)throws Exception{
        var state=call("GET","/api/v1/lots/"+lot+"/administration",null,token);
        assertThat(state.status()).as(state.body().toString()).isEqualTo(200);
        var quantity=jdbc.queryForObject("select quantity from lots where id=?",BigDecimal.class,lot);
        var body=new HashMap<String,Object>();body.put("version",state.body().path("lotVersion").asLong());body.put("styleVersion",state.body().path("styleVersion").asLong());body.put("quantity",quantity);body.put("confirmed",true);body.put("reason","Order restarted after review");
        return call("POST","/api/v1/lots/"+lot+"/resume-production",body,token);
    }
    @Test void resumeRequiresExplicitVerificationAndAuditsServerRecordedTrolley()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");production.cancelLot(f.lot(),"Hold",f.actor());
        var preview=call("GET","/api/v1/lots/"+f.lot()+"/administration",null,admin).body();
        assertThat(preview.path("recordedLocation").path("id").asText()).isEqualTo(f.trolley().toString());
        var body=new HashMap<String,Object>();body.put("version",preview.path("lotVersion").asLong());body.put("styleVersion",preview.path("styleVersion").asLong());body.put("quantity",10);body.put("reason","Restart");
        assertThat(call("POST","/api/v1/lots/"+f.lot()+"/resume-production",body,admin).status()).isEqualTo(400);
        body.put("confirmed",false);
        assertThat(call("POST","/api/v1/lots/"+f.lot()+"/resume-production",body,admin).status()).isEqualTo(400);
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,f.lot())).isEqualTo("CANCELLED");
        assertThat(resumeProduction(f.lot(),admin).status()).isEqualTo(200);
        var detail=json.readTree(jdbc.queryForObject("select detail::text from lot_journey_events where lot_id=? and event_type='PRODUCTION_RESUMED'",String.class,f.lot()));
        assertThat(detail.path("locationConfirmed").asBoolean()).isTrue();
        assertThat(detail.path("recordedLocation").path("id").asText()).isEqualTo(f.trolley().toString());
        assertThat(detail.path("recordedLocation").path("type").asText()).isEqualTo("TROLLEY");
    }
    @Test void cancelledLotWithMissingAllocationCannotResumeOnStaleLocation()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");production.cancelLot(f.lot(),"Hold",f.actor());
        jdbc.update("update lot_trolley_assignments set released_at=now() where lot_id=?",f.lot());
        assertThat(resumeProduction(f.lot(),admin).status()).isEqualTo(409);
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,f.lot())).isEqualTo("CANCELLED");
    }
    @Test void cancelledStoredLotRetainsStorageAndResumesSameLotWithOriginalQuantityAndHistory()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");UUID unit=givenStorageUnit(f.actor());
        placements.receiveAndPlace(f.visit(),f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.STORAGE,null,unit));
        production.updateLotQuantity(f.lot(),9,"Correction",f.actor());
        String number=jdbc.queryForObject("select lot_number from lots where id=?",String.class,f.lot());
        assertThat(call("POST","/api/v1/lots/"+f.lot()+"/cancel",Map.of("reason","Order on hold"),admin).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from storage_occupancies where lot_id=? and retrieved_at is null",Integer.class,f.lot())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from process_executions where id=?",String.class,f.execution())).isEqualTo("SUSPENDED");
        assertThatThrownBy(()->operations.retrieveStorage(unit,f.lot(),givenTrolley(),f.actor())).isInstanceOf(BusinessRuleException.class);
        var resumed=resumeProduction(f.lot(),admin);assertThat(resumed.status()).as(resumed.body().toString()).isEqualTo(200);
        assertThat(resumed.body().path("status").asText()).isEqualTo("IN_STORAGE");assertThat(resumed.body().path("lot_number").asText()).isEqualTo(number);
        assertThat(resumed.body().path("quantity").asInt()).isEqualTo(9);assertThat(resumed.body().path("original_quantity").asInt()).isEqualTo(10);
        assertThat(jdbc.queryForObject("select count(*) from lot_quantity_changes where lot_id=?",Integer.class,f.lot())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from lot_cancellations where lot_id=? and resumed_at is not null",Integer.class,f.lot())).isEqualTo(1);
    }
    @Test void cancelledRemovedStorageLotCannotResumeWithoutRecordedLocationAndKeepsCompletedWork()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");UUID unit=givenStorageUnit(f.actor());
        placements.receiveAndPlace(f.visit(),f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.STORAGE,null,unit));
        jdbc.update("update process_executions set status='COMPLETED',completed_at=now() where id=?",f.execution());
        production.cancelLot(f.lot(),"Removed",f.actor());
        assertThat(confirmRemoval(f.lot(),unit,admin).status()).isEqualTo(200);
        var state=call("GET","/api/v1/lots/"+f.lot()+"/administration",null,admin);
        assertThat(state.body().path("recordedLocation").path("known").asBoolean()).isFalse();
        assertThat(state.body().path("resumeBlockedReason").asText()).contains("physical location");
        var resumed=resumeProduction(f.lot(),admin);assertThat(resumed.status()).as(resumed.body().toString()).isEqualTo(409);
        assertThat(resumed.body().path("code").asText()).isEqualTo("PHYSICAL_LOCATION_UNKNOWN");
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,f.lot())).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("select status from process_executions where id=?",String.class,f.execution())).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select count(*) from storage_occupancies where lot_id=? and retrieved_at is null",Integer.class,f.lot())).isZero();
    }
    @Test void cancelledProcessingKeepsMachineReservedAndResumesPausedUntilOperatorActs()throws Exception{
        var f=givenDispatchedLot("DEVICES");String admin=login("admin","PC");UUID machine=UUID.randomUUID();
        jdbc.update("insert into machines(id,station_id,process_id,name,machine_type) values (?,?,?,?,?)",machine,f.station(),f.process(),"Cancellation machine","GENERAL");
        nfc.registerAndAssign("CANCEL-TAG-"+machine,"MACHINE",machine,f.actor(),"Machine");
        placements.receiveAndPlace(f.visit(),f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,f.execution(),null));
        machines.transition(f.execution(),"start",null,null,List.of("CANCEL-TAG-"+machine),f.actor());
        production.cancelLot(f.lot(),"Hold",f.actor());
        assertThat(jdbc.queryForObject("select status from machines where id=?",String.class,machine)).isEqualTo("IN_USE");
        assertThatThrownBy(()->machines.transition(f.execution(),"resume",null,null,List.of(),f.actor())).isInstanceOf(BusinessRuleException.class);
        assertThat(resumeProduction(f.lot(),admin).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select status from process_executions where id=?",String.class,f.execution())).isEqualTo("PAUSED");
        machines.transition(f.execution(),"resume",null,null,List.of(),f.actor());
        production.cancelLot(f.lot(),"Remove machine",f.actor());
        assertThat(confirmRemoval(f.lot(),machine,admin).status()).isEqualTo(200);
        assertThat(resumeProduction(f.lot(),admin).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select status from process_executions where id=?",String.class,f.execution())).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select status from machines where id=?",String.class,machine)).isEqualTo("AVAILABLE");
    }
    @Test void cancelledTransitCanResumeOnItsRecordedTrolleyButCannotResumeAfterRemoval()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");production.cancelLot(f.lot(),"Transit hold",f.actor());
        assertThatThrownBy(()->operations.dispatch(f.lot(),f.actor())).isInstanceOf(BusinessRuleException.class);
        assertThatThrownBy(()->placements.receiveAndPlace(f.visit(),f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,f.execution(),null))).isInstanceOf(BusinessRuleException.class);
        assertThat(resumeProduction(f.lot(),admin).body().path("status").asText()).isEqualTo("DISPATCHED");
        production.cancelLot(f.lot(),"Return to preparation",f.actor());assertThat(confirmRemoval(f.lot(),f.trolley(),admin).status()).isEqualTo(200);
        var resumed=resumeProduction(f.lot(),admin);assertThat(resumed.status()).as(resumed.body().toString()).isEqualTo(409);
        assertThat(resumed.body().path("code").asText()).isEqualTo("PHYSICAL_LOCATION_UNKNOWN");
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,f.lot())).isEqualTo("CANCELLED");
    }
    @Test void resumeUsesLatestRemainingRecipeAndPreservesCompletedExecutionIdentity()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");
        placements.receiveAndPlace(f.visit(),f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,f.execution(),null));
        machines.transition(f.execution(),"start",null,f.tag(),List.of(),f.actor());machines.transition(f.execution(),"complete",null,null,List.of(),f.actor());
        production.cancelLot(f.lot(),"Recipe review",f.actor());
        revisions.revise(f.style(),null,List.of(f.process(),f.secondProcess(),f.secondProcess()),null,"Repeat remaining process",StyleRevisionService.Scope.UNSTARTED,f.actor(),"PRODUCTION_MANAGER");
        var state=call("GET","/api/v1/lots/"+f.lot()+"/administration",null,admin);assertThat(state.body().path("routeChanged").asBoolean()).isTrue();assertThat(state.body().path("remainingRoute").size()).isEqualTo(2);
        var resumed=resumeProduction(f.lot(),admin);assertThat(resumed.status()).as(resumed.body().toString()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select status from process_executions where id=?",String.class,f.execution())).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select count(*) from process_executions pe join station_visits sv on sv.id=pe.station_visit_id where sv.lot_id=? and pe.status='PENDING'",Integer.class,f.lot())).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from lot_route_revisions where lot_id=?",Integer.class,f.lot())).isEqualTo(1);
    }
    @Test void manualRemovalRejectsStaleVersionAndForeignResourcesAndPadCannotAdministerLot()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");production.cancelLot(f.lot(),"Hold",f.actor());
        long version=jdbc.queryForObject("select version from lots where id=?",Long.class,f.lot());
        assertThat(call("POST","/api/v1/lots/"+f.lot()+"/confirm-removal",Map.of("resourceIds",List.of(f.trolley()),"version",version-1,"reason","Removed"),admin).status()).isEqualTo(409);
        assertThat(call("POST","/api/v1/lots/"+f.lot()+"/confirm-removal",Map.of("resourceIds",List.of(givenTrolley()),"version",version,"reason","Removed"),admin).status()).isEqualTo(409);
        String pad=login("admin","PAD");
        assertThat(call("GET","/api/v1/lots/"+f.lot()+"/administration",null,pad).status()).isEqualTo(403);
        assertThat(call("POST","/api/v1/lots/"+f.lot()+"/cancel",Map.of("reason","No Portal"),pad).status()).isEqualTo(403);
        assertThat(jdbc.queryForObject("select status from trolleys where id=?",String.class,f.trolley())).isEqualTo("IN_USE");
    }

    @Test void resumedChangedRouteDispatchesFromActualSourceToLatestPendingDestination()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");
        placements.receiveAndPlace(f.visit(),f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,f.execution(),null));
        machines.transition(f.execution(),"start",null,f.tag(),List.of(),f.actor());machines.transition(f.execution(),"complete",null,null,List.of(),f.actor());
        production.cancelLot(f.lot(),"Different destination",f.actor());
        UUID station=UUID.randomUUID(),process=UUID.randomUUID();
        jdbc.update("insert into stations(id,code,name) values (?,?,'Resume destination')",station,"RESUME-S-"+station);
        jdbc.update("insert into processes(id,station_id,code,name) values (?,?,?,'Resume work')",process,station,"RESUME-P-"+process);
        revisions.revise(f.style(),null,List.of(f.process(),process),null,"New destination",StyleRevisionService.Scope.UNSTARTED,f.actor(),"PRODUCTION_MANAGER");
        var resumed=resumeProduction(f.lot(),admin);assertThat(resumed.status()).as(resumed.body().toString()).isEqualTo(200);
        assertThat(resumed.body().path("status").asText()).isEqualTo("READY_FOR_DISPATCH");
        assertThat(resumed.body().path("current_route_sequence").asInt()).isEqualTo(1);
        operations.linkTrolley(f.lot(),givenTrolley(),f.actor());operations.dispatch(f.lot(),f.actor());
        assertThat(jdbc.queryForObject("select lr.station_id from lot_route_entries lr join lots l on l.id=lr.lot_id where l.id=? and lr.sequence_no=l.current_route_sequence",UUID.class,f.lot())).isEqualTo(station);
    }
    @Test void resumedPreparationCanReceiveAnotherRecipeRevisionWithoutDeletingItsCancellationHistory()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");
        UUID lot=production.createLot(f.style(),10,f.actor());production.cancelLot(lot,"Before loading",f.actor());
        assertThat(resumeProduction(lot,admin).status()).isEqualTo(200);
        revisions.revise(f.style(),null,List.of(f.process(),f.secondProcess(),f.secondProcess()),null,"Revised preparation",StyleRevisionService.Scope.UNSTARTED,f.actor(),"PRODUCTION_MANAGER");
        assertThat(jdbc.queryForObject("select count(*) from lot_cancellations where lot_id=?",Integer.class,lot)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from lot_cancellation_steps cs join lot_cancellations c on c.id=cs.cancellation_id where c.lot_id=?",Integer.class,lot)).isEqualTo(2);
        assertThat(call("GET","/api/v1/lots/"+lot,null,admin).body().path("preparation_stage").asBoolean()).isTrue();
        operations.linkTrolley(lot,givenTrolley(),f.actor());operations.dispatch(lot,f.actor());
        assertThat(call("GET","/api/v1/lots/"+lot,null,admin).body().path("preparation_stage").asBoolean()).isTrue();
    }
    private Map<String,Object> durationStep(UUID process,Integer seconds){var result=new HashMap<String,Object>();result.put("processId",process);result.put("targetDurationSeconds",seconds);return result;}
    private UUID durationStyle(String token,List<Map<String,Object>> steps)throws Exception{
        Reply created=call("POST","/api/v1/styles",Map.of("styleNumber","DURATION-"+UUID.randomUUID(),"processes",steps,"quantityUnit","PIECES"),token);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);return UUID.fromString(created.body().path("id").asText());
    }
    private List<Integer> executionTargets(UUID lot){return jdbc.queryForList("select pe.planned_duration_seconds from process_executions pe join station_visits sv on sv.id=pe.station_visit_id join lot_route_entries lr on lr.id=sv.lot_route_entry_id where sv.lot_id=? and not(pe.status='SKIPPED' and coalesce(pe.reason,'') like 'Superseded by Manager route revision:%') order by lr.sequence_no,pe.sequence_no",Integer.class,lot);}
    @Test void styleDurationTargetsAreIndependentForStylesAndRepeatedOccurrences()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");
        UUID first=durationStyle(admin,List.of(durationStep(f.process(),1200),durationStep(f.process(),2100),durationStep(f.secondProcess(),null)));
        UUID second=durationStyle(admin,List.of(durationStep(f.process(),900)));
        var route=call("GET","/api/v1/styles/"+first+"/derived-route",null,admin).body().get(0).path("processes");
        assertThat(route.get(0).path("targetDurationSeconds").asInt()).isEqualTo(1200);assertThat(route.get(1).path("targetDurationSeconds").asInt()).isEqualTo(2100);
        production.release(first);production.release(second);
        UUID a=production.createLot(first,10,f.actor()),b=production.createLot(second,10,f.actor());
        assertThat(executionTargets(a)).containsExactly(1200,2100,null);assertThat(executionTargets(b)).containsExactly(900);
        jdbc.update("update processes set target_duration_seconds=9999 where id=?",f.process());
        assertThat(executionTargets(production.createLot(first,10,f.actor()))).containsExactly(1200,2100,null);
    }
    @Test void styleDurationDraftEditingClearsAndValidatesEachOccurrenceWithoutChangingProcessMaster()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");UUID style=durationStyle(admin,List.of(durationStep(f.process(),125)));
        var request=new HashMap<String,Object>();request.put("processes",List.of(durationStep(f.process(),null)));request.put("lotCount",0);
        assertThat(call("PUT","/api/v1/styles/"+style,request,admin).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select target_duration_seconds from style_processes where style_id=?",Integer.class,style)).isNull();
        request.put("processes",List.of(durationStep(f.process(),-1)));assertThat(call("PUT","/api/v1/styles/"+style,request,admin).status()).isEqualTo(400);
        request.put("processes",List.of(durationStep(f.process(),125)));request.put("processIds",List.of(f.process()));assertThat(call("PUT","/api/v1/styles/"+style,request,admin).status()).isEqualTo(400);
        assertThat(jdbc.queryForObject("select target_duration_seconds from processes where id=?",Integer.class,f.process())).isNull();
    }
    @Test void styleDurationRevisionChangesOnlyUnstartedExecutionTargetsAndPreservesActiveWork()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");UUID style=durationStyle(admin,List.of(durationStep(f.process(),100),durationStep(f.secondProcess(),200)));production.release(style);
        UUID lot=production.createLot(style,10,f.actor()),visit=jdbc.queryForObject("select id from station_visits where lot_id=?",UUID.class,lot),execution=jdbc.queryForObject("select pe.id from process_executions pe where pe.station_visit_id=? and sequence_no=1",UUID.class,visit);
        operations.linkTrolley(lot,givenTrolley(),f.actor());operations.dispatch(lot,f.actor());placements.receiveAndPlace(visit,f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,execution,null));machines.transition(execution,"start",null,f.tag(),List.of(),f.actor());
        var result=call("POST","/api/v1/styles/"+style+"/revisions/in-progress",Map.of("processes",List.of(durationStep(f.process(),300),durationStep(f.secondProcess(),400)),"reason","Updated recipe targets"),admin);
        assertThat(result.status()).as(result.body().toString()).isEqualTo(200);
        assertThat(executionTargets(lot)).containsExactly(100,400);assertThat(jdbc.queryForObject("select status from process_executions where id=?",String.class,execution)).isEqualTo("IN_PROGRESS");
        assertThat(executionTargets(production.createLot(style,10,f.actor()))).containsExactly(300,400);
        assertThat(jdbc.queryForObject("select before_snapshot::text from style_revisions where style_id=?",String.class,style)).contains("target_duration_seconds");
    }
    @Test void styleDurationResumeAdoptsLatestUnstartedTargetWithoutReplacingTheInterruptedExecution()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");
        jdbc.update("update style_processes set target_duration_seconds=100 where style_id=?",f.style());
        jdbc.update("update process_executions set planned_duration_seconds=100 where station_visit_id=?",f.visit());
        placements.receiveAndPlace(f.visit(),f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,f.execution(),null));machines.transition(f.execution(),"start",null,f.tag(),List.of(),f.actor());production.cancelLot(f.lot(),"On hold",f.actor());
        assertThat(call("POST","/api/v1/styles/"+f.style()+"/revisions/unstarted",Map.of("processes",List.of(durationStep(f.process(),300),durationStep(f.secondProcess(),400)),"reason","New timing"),admin).status()).isEqualTo(200);
        var result=resumeProduction(f.lot(),admin);assertThat(result.status()).as(result.body().toString()).isEqualTo(200);
        assertThat(executionTargets(f.lot())).containsExactly(100,400);assertThat(jdbc.queryForObject("select status from process_executions where id=?",String.class,f.execution())).isEqualTo("PAUSED");
    }
    @Test void styleDurationLegacyIdOnlyClientsKeepExistingOccurrenceTargets()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");UUID style=durationStyle(admin,List.of(durationStep(f.process(),100),durationStep(f.process(),200)));
        assertThat(call("PUT","/api/v1/styles/"+style,Map.of("processIds",List.of(f.process(),f.process()),"lotCount",0),admin).status()).isEqualTo(200);
        assertThat(jdbc.queryForList("select target_duration_seconds from style_processes where style_id=? order by sequence_no",Integer.class,style)).containsExactly(100,200);
    }
    @Test void styleDurationDelayReportUsesTheExecutionSnapshotInsteadOfProcessMaster()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC");
        jdbc.update("update processes set target_duration_seconds=60 where id=?",f.process());
        jdbc.update("update process_executions set status='COMPLETED',planned_duration_seconds=1200,started_at=now()-interval '30 minutes',completed_at=now() where id=?",f.execution());
        String report=jdbc.queryForObject("select id::text from report_categories where report_key='delay-bottleneck'",String.class);
        String today=LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();
        var result=download("/api/v1/reports/"+report+"/export",Map.of("format","csv","from",today,"to",today,"lotIds",List.of(f.lot())),admin);
        assertThat(result.status()).isEqualTo(200);
        String number=jdbc.queryForObject("select lot_number from lots where id=?",String.class,f.lot());
        String line=new String(result.body(),java.nio.charset.StandardCharsets.UTF_8).lines().filter(row->row.contains(number)).findFirst().orElseThrow();
        assertThat(new BigDecimal(line.split(",",-1)[6].replace("\"",""))).isEqualByComparingTo("20");
    }
    @Test void styleDurationMigrationCopiesLegacyDefaultsAndPreservesExistingExecutionSnapshots()throws Exception{
        String schema="duration_upgrade_"+UUID.randomUUID().toString().replace("-","");
        var source=new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword());
        Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).target("29").load().migrate();
        var old=new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl()+"&currentSchema="+schema,postgres.getUsername(),postgres.getPassword()));
        UUID station=UUID.randomUUID(),process=UUID.randomUUID(),style=UUID.randomUUID(),lot=UUID.randomUUID(),route=UUID.randomUUID(),visit=UUID.randomUUID(),execution=UUID.randomUUID();
        old.update("insert into stations(id,code,name) values (?,'DURATION-UPGRADE','Upgrade station')",station);
        old.update("insert into processes(id,code,name,station_id,target_duration_seconds) values (?,'DURATION-UPGRADE','Upgrade process',?,900)",process,station);
        old.update("insert into styles(id,style_number,status,quantity_unit) values (?,'DURATION-UPGRADE','RELEASED','PIECES')",style);
        old.update("insert into style_processes(style_id,process_id,sequence_no) values (?,?,1),(?,?,2)",style,process,style,process);
        old.update("insert into lots(id,style_id,lot_number,status,quantity,lot_sequence) values (?,?,'DURATION-UPGRADE-1','IN_PROCESS',10,1)",lot,style);
        old.update("insert into lot_route_entries(id,lot_id,station_id,sequence_no,status) values (?,?,?,1,'RECEIVED')",route,lot,station);
        old.update("insert into station_visits(id,lot_id,lot_route_entry_id,station_id,status) values (?,?,?,?,'RECEIVED')",visit,lot,route,station);
        old.update("insert into process_executions(id,station_visit_id,process_id,sequence_no,status,started_at) values (?,?,?,1,'IN_PROGRESS',now())",execution,visit,process);
        old.update("update process_executions set planned_duration_seconds=600 where id=?",execution);
        var latest=Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).load();latest.migrate();latest.validate();
        assertThat(old.queryForList("select target_duration_seconds from style_processes where style_id=? order by sequence_no",Integer.class,style)).containsExactly(900,900);
        assertThat(old.queryForObject("select planned_duration_seconds from process_executions where id=?",Integer.class,execution)).isEqualTo(600);
        UUID next=UUID.randomUUID();old.update("insert into process_executions(id,station_visit_id,process_id,sequence_no,status,style_process_sequence,planned_duration_seconds) values (?,?,?,2,'PENDING',2,1500)",next,visit,process);
        assertThat(old.queryForObject("select planned_duration_seconds from process_executions where id=?",Integer.class,next)).isEqualTo(1500);
    }
    @Test void styleConfiguratorCanSaveCanonicalProcessEntriesWithIndependentDurations()throws Exception{
        var f=givenDispatchedLot("PROCESS");String admin=login("admin","PC"),name="duration-author-"+UUID.randomUUID();
        var created=call("POST","/api/v1/users",Map.of("username",name,"displayName","Duration author","initialPassword","1234","role","STYLE_CONFIGURATOR"),admin);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(200);
        String configurator=login(name,"PC");
        UUID style=durationStyle(configurator,List.of(durationStep(f.process(),1200),durationStep(f.process(),2100)));
        assertThat(jdbc.queryForList("select target_duration_seconds from style_processes where style_id=? order by sequence_no",Integer.class,style)).containsExactly(1200,2100);
        assertThat(jdbc.queryForObject("select created_by from styles where id=?",UUID.class,style)).isEqualTo(jdbc.queryForObject("select id from users where username=?",UUID.class,name));
        var missing=call("POST","/api/v1/styles",Map.of("styleNumber","EMPTY-"+UUID.randomUUID()),configurator);
        assertThat(missing.status()).isEqualTo(400);
        assertThat(missing.body().path("detail").asText()).contains("at least one process");
    }
    @Test void padPausedFilterUsesCurrentOwnedProcessBeforeSearchCountsAndPagination()throws Exception{
        String admin=login("admin","PC");var f=givenDispatchedLot("PROCESS");UUID user=givenAssignedRecipient(f,admin);
        String manager=login(jdbc.queryForObject("select username from users where id=?",String.class,user),"PAD");
        placements.receiveAndPlace(f.visit(),f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,f.execution(),null));
        machines.transition(f.execution(),"start",null,f.tag(),List.of(),f.actor());machines.transition(f.execution(),"pause","Hold",null,List.of(),f.actor());
        for(int i=0;i<3;i++){
            UUID lot=production.createLot(f.style(),10,f.actor());
            jdbc.update("update lots set status='AT_STATION',current_location_type='PROCESS_AREA',current_location_id=? where id=?",f.station(),lot);
            jdbc.update("update lot_route_entries set status='RECEIVED' where lot_id=?",lot);
            jdbc.update("update station_visits set status='RECEIVED',received_at=now() where lot_id=?",lot);
            jdbc.update("update process_executions set status=?,started_at=now() where station_visit_id in(select id from station_visits where lot_id=?) and sequence_no=1",i<2?"PAUSED":"IN_PROGRESS",lot);
            jdbc.update("update lots set status='WAITING',waiting_started_at=now() where id=?",lot);
        }
        String styleName=jdbc.queryForObject("select style_number from styles where id=?",String.class,f.style());
        String query="/api/v1/notifications?processStatus=PAUSED&status=WAITING,IN_PROCESS,IN_STORAGE,AT_QC&search="+styleName;
        var first=call("GET",query+"&size=1",null,manager);assertThat(first.status()).as(first.body().toString()).isEqualTo(200);
        assertThat(first.body().path("totalElements").asInt()).isEqualTo(3);assertThat(first.body().path("items").size()).isEqualTo(1);
        var last=call("GET",query+"&size=1&page=2",null,manager);assertThat(last.body().path("totalElements").asInt()).isEqualTo(3);
        assertThat(last.body().path("items").get(0).path("payload").path("lotId").asText()).isNotEqualTo(first.body().path("items").get(0).path("payload").path("lotId").asText());
        production.cancelLot(f.lot(),"Hold order",f.actor());
        assertThat(call("GET",query,null,manager).body().path("totalElements").asInt()).isEqualTo(2);
        assertThat(resumeProduction(f.lot(),admin).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,f.lot())).isEqualTo("WAITING");
        assertThat(call("GET",query,null,manager).body().path("totalElements").asInt()).isEqualTo(3);
        machines.transition(f.execution(),"resume",null,null,List.of(),f.actor());
        assertThat(call("GET",query,null,manager).body().path("totalElements").asInt()).isEqualTo(2);
        jdbc.update("delete from user_process_assignments where user_id=?",user);
        assertThat(call("GET",query,null,manager).body().path("totalElements").asInt()).isZero();
        assertThat(call("GET","/api/v1/notifications?processStatus=invalid",null,manager).status()).isEqualTo(400);
    }
    @Test void padPausedFilterDoesNotMatchAnotherManagersOrFutureVisitPausedProcess()throws Exception{
        String admin=login("admin","PC");var f=givenDispatchedLot("PROCESS");UUID user=givenAssignedRecipient(f,admin);
        String manager=login(jdbc.queryForObject("select username from users where id=?",String.class,user),"PAD");
        placements.receiveAndPlace(f.visit(),f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,f.execution(),null));
        jdbc.update("update process_executions set status='PAUSED' where station_visit_id=? and process_id=?",f.visit(),f.secondProcess());
        String query="/api/v1/notifications?processStatus=PAUSED&search="+f.lot();
        assertThat(call("GET",query,null,manager).body().path("totalElements").asInt()).isZero();
        UUID route=UUID.randomUUID(),visit=UUID.randomUUID();
        jdbc.update("insert into lot_route_entries(id,lot_id,station_id,sequence_no) values (?,?,?,2)",route,f.lot(),f.station());
        jdbc.update("insert into station_visits(id,lot_id,lot_route_entry_id,station_id,status) values (?,?,?,?,'EXPECTED')",visit,f.lot(),route,f.station());
        jdbc.update("insert into process_executions(id,station_visit_id,process_id,sequence_no,status) values (?,?,?,1,'PAUSED')",UUID.randomUUID(),visit,f.process());
        assertThat(call("GET",query,null,manager).body().path("totalElements").asInt()).isZero();
    }
    @Test void padCancelledLotsRemainVisibleForNewCurrentAssignmentsAndExcludeUnvisitedStations()throws Exception{
        String admin=login("admin","PC");var f=givenDispatchedLot("PROCESS");var future=givenDispatchedLot("PROCESS");
        UUID style=production.createConfiguredStyle("CANCEL-VIEW-"+UUID.randomUUID(),null,f.actor(),List.of(f.process(),future.process()));production.release(style);
        UUID lot=production.createLot(style,10,f.actor()),trolley=givenTrolley();
        operations.linkTrolley(lot,trolley,f.actor());operations.dispatch(lot,f.actor());
        UUID visit=jdbc.queryForObject("select sv.id from station_visits sv join lot_route_entries lr on lr.id=sv.lot_route_entry_id where sv.lot_id=? and lr.sequence_no=1",UUID.class,lot);
        UUID execution=jdbc.queryForObject("select id from process_executions where station_visit_id=?",UUID.class,visit);
        placements.receiveAndPlace(visit,f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.PROCESS_AREA,execution,null));
        machines.transition(execution,"start",null,f.tag(),List.of(),f.actor());machines.transition(execution,"complete",null,null,List.of(),f.actor());
        assertThat(jdbc.queryForObject("select status from lots where id=?",String.class,lot)).isEqualTo("READY_FOR_DISPATCH");
        production.cancelLot(lot,"Customer order withdrawn",f.actor());
        UUID currentUser=givenAssignedRecipient(f,admin),futureUser=givenAssignedRecipient(future,admin);
        String current=login(jdbc.queryForObject("select username from users where id=?",String.class,currentUser),"PAD");
        String next=login(jdbc.queryForObject("select username from users where id=?",String.class,futureUser),"PAD");
        String query="/api/v1/notifications?status=CANCELLED&search="+lot;
        var visible=call("GET",query,null,current);assertThat(visible.status()).as(visible.body().toString()).isEqualTo(200);
        assertThat(visible.body().path("totalElements").asInt()).isEqualTo(1);
        assertThat(visible.body().path("items").get(0).path("payload").path("cancellationReason").asText()).isEqualTo("Customer order withdrawn");
        assertThat(visible.body().path("items").get(0).path("payload").path("processExecutions").get(0).path("status").asText()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select count(*) from notifications where recipient_user_id=? and payload->>'lotId'=?",Integer.class,currentUser,lot.toString())).isZero();
        // Even a historical delivery cannot expose another station's current cancelled lot.
        jdbc.update("insert into notifications(id,recipient_user_id,event_type,payload) values (?,?,'INCOMING_LOT',?::jsonb)",UUID.randomUUID(),futureUser,json.writeValueAsString(Map.of("lotId",lot)));
        assertThat(call("GET",query,null,next).body().path("totalElements").asInt()).isZero();
        UUID ready=production.createLot(style,10,f.actor());production.cancelLot(ready,"Never dispatched",f.actor());
        jdbc.update("insert into notifications(id,recipient_user_id,event_type,payload) values (?,?,'INCOMING_LOT',?::jsonb)",UUID.randomUUID(),currentUser,json.writeValueAsString(Map.of("lotId",ready)));
        assertThat(call("GET","/api/v1/notifications?status=CANCELLED&search="+ready,null,current).body().path("totalElements").asInt()).isZero();
        jdbc.update("delete from user_process_assignments where user_id=?",currentUser);
        assertThat(call("GET",query,null,current).body().path("totalElements").asInt()).isZero();
    }
    @Test void padCancelledStoredLotsRetainResourcesAndReturnToNormalFeedAfterPortalResume()throws Exception{
        String admin=login("admin","PC");var f=givenDispatchedLot("PROCESS");UUID user=givenAssignedRecipient(f,admin);
        String manager=login(jdbc.queryForObject("select username from users where id=?",String.class,user),"PAD");
        UUID storage=givenStorageUnit(f.actor());placements.receiveAndPlace(f.visit(),f.actor(),new PlacementService.PlacementCommand(PlacementService.DestinationType.STORAGE,null,storage));production.cancelLot(f.lot(),"Stock review",f.actor());
        String query="/api/v1/notifications?status=CANCELLED&search="+f.lot();
        var result=call("GET",query,null,manager);assertThat(result.status()).isEqualTo(200);assertThat(result.body().path("totalElements").asInt()).isEqualTo(1);
        assertThat(result.body().path("items").get(0).path("payload").path("currentLocationType").asText()).isEqualTo("STORAGE");
        assertThat(jdbc.queryForObject("select count(*) from storage_occupancies where lot_id=? and retrieved_at is null",Integer.class,f.lot())).isEqualTo(1);
        assertThat(call("POST","/api/v1/lots/"+f.lot()+"/resume-production",Map.of(),manager).status()).isEqualTo(403);
        assertThat(resumeProduction(f.lot(),admin).status()).isEqualTo(200);
        assertThat(call("GET",query,null,manager).body().path("totalElements").asInt()).isZero();
        assertThat(call("GET","/api/v1/notifications?status=IN_STORAGE&search="+f.lot(),null,manager).body().path("totalElements").asInt()).isEqualTo(1);
    }
}
