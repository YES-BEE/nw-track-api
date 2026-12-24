package com.yesbee.nwtrack;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yesbee.nwtrack.auth.AccessTokenService;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import java.util.zip.ZipEntry;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"nwtrack.outbox.enabled=false", "nwtrack.imports.enabled=true", "nwtrack.imports.directory=target/test-imports"})
@Testcontainers(disabledWithoutDocker = true)
class TrolleyImportIntegrationTest {
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    @DynamicPropertySource static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", postgres::getJdbcUrl); r.add("spring.datasource.username", postgres::getUsername);
        r.add("spring.datasource.password", postgres::getPassword); r.add("spring.flyway.enabled", () -> true);
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;
    @Autowired AccessTokenService tokens;
    @Autowired TransactionTemplate transaction;
    @LocalServerPort int port;
    final HttpClient client = HttpClient.newHttpClient();
    record Reply(int status, JsonNode body) {}

    String session() {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into users(id,username,display_name,password_hash) values (?,?,?,?)", id, "import-"+id, "Import operator", passwords.encode("1234"));
        jdbc.update("insert into user_roles select ?,id from roles where code='ADMIN_IT'", id);
        return transaction.execute(s -> tokens.issue(id, "PC").accessToken());
    }
    Reply call(String method, String path, Object body, String token) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/v1/trolleys"+path))
                .header("Authorization", "Bearer "+token).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        var res = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(res.statusCode(), json.readTree(res.body()));
    }
    Reply upload(String token, String mode, List<List<String>> rows) throws Exception {
        return uploadBytes(token, mode, "fleet.xlsx", workbook(rows));
    }
    byte[] workbook(List<List<String>> rows) throws Exception {
        try (var wb = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var data = wb.createSheet("Data");
            var header = data.createRow(0);
            List<String> names = List.of("Trolley Code", "Tag Name", "Physical Tag UID");
            for (int c = 0; c < 3; c++) header.createCell(c).setCellValue(names.get(c));
            for (int i = 0; i < rows.size(); i++) {
                var row = data.createRow(i+1);
                for (int c = 0; c < 3; c++) row.createCell(c).setCellValue(rows.get(i).get(c));
            }
            wb.write(out); return out.toByteArray();
        }
    }
    Reply uploadBytes(String token, String mode, String name, byte[] bytes) throws Exception {
        String boundary = "ImportBoundary"+UUID.randomUUID();
        var out = new ByteArrayOutputStream();
        out.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\""+name+"\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(bytes); out.write(("\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.UTF_8));
        var req = HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/v1/trolleys/imports?mode="+mode))
                .header("Authorization", "Bearer "+token).header("Content-Type", "multipart/form-data; boundary="+boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray())).build();
        var res = client.send(req, HttpResponse.BodyHandlers.ofString());
        return new Reply(res.statusCode(), json.readTree(res.body()));
    }
    JsonNode settled(String id, String token) throws Exception {
        for (int n = 0; n < 200; n++) {
            var reply = call("GET", "/imports/"+id, null, token);
            assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);
            if (!Set.of("PROCESSING", "COMMITTING").contains(reply.body().path("state").asText())) return reply.body();
            Thread.sleep(100);
        }
        throw new AssertionError("Import did not finish: "+id);
    }
    String draft(String token, String mode, List<List<String>> rows) throws Exception {
        var reply = upload(token, mode, rows);
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(202);
        return reply.body().path("id").asText();
    }

    @Test void givenSameNamedTrolleyAndTagWhenUploadedTwiceBeforeConfirmationThenBothDraftsAreValid() throws Exception {
        String token=session(), code="T"+UUID.randomUUID();
        var rows=List.of(List.of(code,code,"UID"+code));
        for (int attempt=0;attempt<2;attempt++) {
            var preview=settled(draft(token,"CREATE",rows),token);
            assertThat(preview.path("state").asText()).isEqualTo("READY");
        }
        var repeated=settled(draft(token,"CREATE",List.of(rows.getFirst(),List.of("B"+code,code,"B"+code))),token);
        assertThat(repeated.path("errorRows").asInt()).isEqualTo(2);
    }

    @Test void givenOneHundredRowsWhenReviewedThenOnlyConfirmationCreatesAndRetryDoesNotDuplicate() throws Exception {
        String token = session(), prefix = "B"+UUID.randomUUID().toString().substring(0,8).toUpperCase(Locale.ROOT);
        var rows = new ArrayList<List<String>>();
        for (int n=1;n<=100;n++) rows.add(List.of(prefix+String.format("%03d",n), "", ""));
        String id = draft(token, "CREATE", rows);
        var ready = settled(id, token);
        assertThat(ready.path("state").asText()).isEqualTo("READY");
        assertThat(ready.path("totalRows").asInt()).isEqualTo(100);
        assertThat(jdbc.queryForObject("select count(*) from trolleys where code like ?", Integer.class, prefix+"%" )).isZero();
        assertThat(call("POST", "/imports/"+id+"/confirm", Map.of("revision", ready.path("revision").asInt()), token).status()).isEqualTo(202);
        var result = settled(id, token);
        assertThat(result.path("state").asText()).isEqualTo("COMMITTED");
        assertThat(result.path("created").asInt()).isEqualTo(100);
        assertThat(call("POST", "/imports/"+id+"/confirm", Map.of("revision", ready.path("revision").asInt()), token).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from trolleys where code like ?", Integer.class, prefix+"%" )).isEqualTo(100);
        var duplicate = settled(draft(token, "CREATE", rows), token);
        assertThat(duplicate.path("errorRows").asInt()).isEqualTo(100);
        assertThat(duplicate.path("state").asText()).isEqualTo("NEEDS_CORRECTION");
    }

    @Test void givenRepeatedCodesAndUidsWhenValidatedThenEveryAffectedRowHasErrorsAndReportIsReuploadable() throws Exception {
        String token=session(), suffix=UUID.randomUUID().toString();
        String id=draft(token,"CREATE",List.of(List.of("T"+suffix,"N"+suffix,"U"+suffix),List.of("T"+suffix,"N"+suffix,"U"+suffix)));
        var result=settled(id,token);
        assertThat(result.path("errorRows").asInt()).isEqualTo(2);
        var rows=call("GET","/imports/"+id+"/rows?filter=errors&size=100",null,token).body();
        assertThat(rows.path("items").size()).isEqualTo(2);
        assertThat(rows.path("items").get(0).path("rowNumber").asInt()).isEqualTo(2);
        assertThat(rows.path("items").get(0).path("issues").size()).isGreaterThanOrEqualTo(2);
        assertThat(call("POST","/imports/"+id+"/confirm",Map.of("revision",1),token).status()).isEqualTo(409);
        var report=client.send(HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/v1/trolleys/imports/"+id+"/report"))
                .header("Authorization","Bearer "+token).GET().build(),HttpResponse.BodyHandlers.ofByteArray());
        assertThat(report.statusCode()).isEqualTo(200);
        try(var wb=new XSSFWorkbook(new ByteArrayInputStream(report.body()))) {
            assertThat(wb.getSheet("Data").getLastRowNum()).isEqualTo(2);
            assertThat(wb.getSheet("Errors").getLastRowNum()).isGreaterThanOrEqualTo(4);
        }
        assertThat(uploadBytes(token,"CREATE","report.xlsx",report.body()).status()).isEqualTo(202);
    }

    @Test void givenRegisteredAndNewPhysicalTagsWhenConfirmedThenHistoryAndUidArePreserved() throws Exception {
        String token=session(), suffix=UUID.randomUUID().toString();
        UUID existing=jdbc.queryForObject("insert into nfc_tags(uid,name,active) values (?,?,false) returning id",UUID.class,("000"+suffix).toUpperCase(Locale.ROOT),"N"+suffix);
        String id=draft(token,"CREATE",List.of(List.of("X"+suffix,"N"+suffix,"000"+suffix),List.of("Y"+suffix,"","001"+suffix)));
        var ready=settled(id,token);
        assertThat(ready.path("state").asText()).isEqualTo("READY");
        call("POST","/imports/"+id+"/confirm",Map.of("revision",ready.path("revision").asInt()),token);
        var done=settled(id,token);
        assertThat(done.path("state").asText()).isEqualTo("COMMITTED");
        assertThat(done.path("tagged").asInt()).isEqualTo(2);
        assertThat(done.path("registered").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from nfc_assignment_history where nfc_tag_id=?",Integer.class,existing)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select uid from nfc_tags where id=?",String.class,existing)).isEqualTo(("000"+suffix).toUpperCase(Locale.ROOT));
    }

    @Test void givenAReadyDraftWhenAnotherOperatorCreatesACodeThenTheWholeImportIsRefused() throws Exception {
        String token=session(), suffix=UUID.randomUUID().toString();
        String id=draft(token,"CREATE",List.of(List.of("A"+suffix,"",""),List.of("B"+suffix,"","")));
        var ready=settled(id,token);
        jdbc.update("insert into trolleys(code) values (?)",("B"+suffix).toUpperCase(Locale.ROOT));
        call("POST","/imports/"+id+"/confirm",Map.of("revision",ready.path("revision").asInt()),token);
        assertThat(settled(id,token).path("state").asText()).isEqualTo("NEEDS_CORRECTION");
        assertThat(jdbc.queryForObject("select count(*) from trolleys where code=?",Integer.class,("A"+suffix).toUpperCase(Locale.ROOT))).isZero();
    }

    @Test void givenExistingTrolleyAndNamedTagWhenMatchedThenASecondMatchChangesNothing() throws Exception {
        String token=session(), code="M"+UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
        jdbc.update("insert into trolleys(code) values (?)",code);
        jdbc.update("insert into nfc_tags(uid,name,active) values (?,?,false)","UID"+code,code);
        for(int n=0;n<2;n++) {
            String id=draft(token,"MATCH",List.of(List.of(code,"","")));
            var ready=settled(id,token);
            assertThat(ready.path("state").asText()).isEqualTo("READY");
            call("POST","/imports/"+id+"/confirm",Map.of("revision",ready.path("revision").asInt()),token);
            var done=settled(id,token);
            assertThat(done.path("state").asText()).isEqualTo("COMMITTED");
            assertThat(done.path(n==0?"tagged":"unchanged").asInt()).isEqualTo(1);
        }
        assertThat(jdbc.queryForObject("select count(*) from nfc_assignment_history where nfc_tag_id=(select id from nfc_tags where name=?)",Integer.class,code)).isEqualTo(1);
    }

    @Test void givenADeletedHistoricalTagWithTheSameNameThenMatchingUsesTheCurrentUsableTag() throws Exception {
        String token=session(), code="D"+UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
        jdbc.update("insert into trolleys(code) values (?)",code);
        jdbc.update("insert into nfc_tags(uid,name,active,status) values (?,?,false,'DELETED')","OLD"+code,code);
        UUID current=jdbc.queryForObject("insert into nfc_tags(uid,name,active) values (?,?,false) returning id",UUID.class,"NEW"+code,code);
        String id=draft(token,"MATCH",List.of(List.of(code,"","")));
        var ready=settled(id,token);
        assertThat(ready.path("state").asText()).isEqualTo("READY");
        call("POST","/imports/"+id+"/confirm",Map.of("revision",ready.path("revision").asInt()),token);
        assertThat(settled(id,token).path("state").asText()).isEqualTo("COMMITTED");
        assertThat(jdbc.queryForObject("select active from nfc_tags where id=?",Boolean.class,current)).isTrue();
        assertThat(jdbc.queryForObject("select active from nfc_tags where uid=?",Boolean.class,"OLD"+code)).isFalse();
    }

    @Test void givenAnotherUsersDraftAndWrongFileTypesWhenAccessedThenTheyAreRefused() throws Exception {
        String token=session();
        String id=draft(token,"CREATE",List.of(List.of("P"+UUID.randomUUID(),"","")));
        settled(id,token);
        String other=session();
        for(String path:List.of("/imports/"+id,"/imports/"+id+"/rows")) assertThat(call("GET",path,null,other).status()).isEqualTo(403);
        assertThat(call("POST","/imports/"+id+"/confirm",Map.of("revision",1),other).status()).isEqualTo(403);
        assertThat(uploadBytes(token,"CREATE","fleet.csv",new byte[]{1}).status()).isEqualTo(400);
        assertThat(settled(draft(token,"CREATE",List.of()),token).path("state").asText()).isEqualTo("FAILED");
        var summary=call("GET","/summary",null,token).body();
        assertThat(summary.path("total").asInt()).isEqualTo(summary.path("available").asInt()+summary.path("occupied").asInt()+summary.path("inactive").asInt());
        assertThat(summary.path("total").asInt()).isEqualTo(summary.path("tagged").asInt()+summary.path("pendingUid").asInt());
    }

    @Test void givenSimultaneousConfirmationsThenOnlyOneBatchAndAuditAreCommitted() throws Exception {
        String token=session(), code="C"+UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
        String id=draft(token,"CREATE",List.of(List.of(code,"","")));
        int revision=settled(id,token).path("revision").asInt();
        var first=CompletableFuture.supplyAsync(() -> confirmRequest(id,revision,token));
        var second=CompletableFuture.supplyAsync(() -> confirmRequest(id,revision,token));
        assertThat(first.get().status()).isIn(200,202); assertThat(second.get().status()).isIn(200,202);
        assertThat(settled(id,token).path("state").asText()).isEqualTo("COMMITTED");
        assertThat(jdbc.queryForObject("select count(*) from trolleys where code=?",Integer.class,code)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from audit_log where object_id=? and action='TROLLEY_EXCEL_IMPORT'",Integer.class,UUID.fromString(id))).isEqualTo(1);
    }
    private Reply confirmRequest(String id,int revision,String token) {
        try { return call("POST","/imports/"+id+"/confirm",Map.of("revision",revision),token); }
        catch(Exception e) { throw new CompletionException(e); }
    }

    @Test void givenADatabaseFailureAfterOneTaggedTrolleyThenEveryDomainChangeRollsBack() throws Exception {
        String token=session(), suffix=UUID.randomUUID().toString().replace("-","").toUpperCase(Locale.ROOT);
        String first="A"+suffix, second="B"+suffix, uid="U"+suffix;
        String trigger="import_fail_"+suffix.toLowerCase(Locale.ROOT);
        String id=draft(token,"CREATE",List.of(List.of(first,first,uid),List.of(second,"","")));
        var ready=settled(id,token);
        jdbc.execute("create function "+trigger+"() returns trigger language plpgsql as $$ begin if new.code='"+second+"' then raise exception 'Test write failure'; end if; return new; end $$");
        jdbc.execute("create trigger "+trigger+" before insert on trolleys for each row execute function "+trigger+"()");
        try {
            call("POST","/imports/"+id+"/confirm",Map.of("revision",ready.path("revision").asInt()),token);
            assertThat(settled(id,token).path("state").asText()).isEqualTo("NEEDS_CORRECTION");
            assertThat(jdbc.queryForObject("select count(*) from trolleys where code in (?,?)",Integer.class,first,second)).isZero();
            assertThat(jdbc.queryForObject("select count(*) from nfc_tags where uid=?",Integer.class,uid)).isZero();
            assertThat(jdbc.queryForObject("select count(*) from audit_log where object_id=?",Integer.class,UUID.fromString(id))).isZero();
        } finally { jdbc.execute("drop trigger "+trigger+" on trolleys"); jdbc.execute("drop function "+trigger+"()"); }
    }

    @Test void givenTrolleyOnlyAccessThenTagsAreNotGrantedByTheBulkEndpoint() throws Exception {
        String token=session(), suffix=UUID.randomUUID().toString();
        String id=draft(token,"CREATE",List.of(List.of("E"+suffix,"","")));
        settled(id,token);
        jdbc.update("update trolley_imports set expires_at=now()-interval '1 minute' where id=?",UUID.fromString(id));
        assertThat(call("GET","/imports/"+id,null,token).body().path("code").asText()).isEqualTo("IMPORT_EXPIRED");
        UUID role=UUID.randomUUID(), user=UUID.randomUUID();
        jdbc.update("insert into roles(id,code,name,pc_access,pad_access) values (?,?,?,true,false)",role,"CUSTOM_"+role.toString().replace("-",""),"Trolley import "+role);
        jdbc.update("insert into role_modules(role_id,module_key) values (?,'trolleys')",role);
        jdbc.update("insert into users(id,username,display_name,password_hash) values (?,?,?,?)",user,"limited-"+user,"Limited operator",passwords.encode("1234"));
        jdbc.update("insert into user_roles(user_id,role_id) values (?,?)",user,role);
        String limited=transaction.execute(s -> tokens.issue(user,"PC").accessToken());
        String tagged=draft(limited,"CREATE",List.of(List.of("L"+suffix,"N"+suffix,"U"+suffix)));
        var ready=settled(tagged,limited);
        assertThat(call("POST","/imports/"+tagged+"/confirm",Map.of("revision",ready.path("revision").asInt()),limited).status()).isEqualTo(403);
        assertThat(upload(limited,"MATCH",List.of(List.of("T001","",""))).status()).isEqualTo(403);
    }

    @Test void givenANearly500MbWorkbookWhenUploadedThenItIsSpooledAndValidatedWithoutLoadingItIntoHeap() throws Exception {
        Path large=Files.createTempFile(Path.of("target"),"large-import-",".xlsx");
        String code="BIG"+UUID.randomUUID().toString().toUpperCase(Locale.ROOT), token=session();
        byte[] base=workbook(List.of(List.of(code,"","")));
        long padding=499_900_000L;
        byte[] buffer=new byte[64*1024];
        CRC32 crc=new CRC32();
        for(long remaining=padding;remaining>0;remaining-=buffer.length) crc.update(buffer,0,(int)Math.min(buffer.length,remaining));
        try {
            try(var zip=new ZipOutputStream(Files.newOutputStream(large)); var input=new ZipInputStream(new ByteArrayInputStream(base))) {
                for(ZipEntry entry;(entry=input.getNextEntry())!=null;) {
                    zip.putNextEntry(new ZipEntry(entry.getName()));
                    if("[Content_Types].xml".equals(entry.getName())) {
                        String xml=new String(input.readAllBytes(),StandardCharsets.UTF_8);
                        zip.write(xml.replace("</Types>","<Default Extension=\"bin\" ContentType=\"application/octet-stream\"/></Types>").getBytes(StandardCharsets.UTF_8));
                    } else input.transferTo(zip);
                    zip.closeEntry();
                }
                var filler=new ZipEntry("padding.bin"); filler.setMethod(ZipEntry.STORED);
                filler.setSize(padding); filler.setCompressedSize(padding); filler.setCrc(crc.getValue()); zip.putNextEntry(filler);
                for(long remaining=padding;remaining>0;remaining-=buffer.length) zip.write(buffer,0,(int)Math.min(buffer.length,remaining));
                zip.closeEntry();
            }
            assertThat(Files.size(large)).isBetween(499_900_000L,500_000_000L);
            String boundary="LargeImportBoundary";
            byte[] header=("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\"fleet.xlsx\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8);
            byte[] footer=("\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.UTF_8);
            var req=HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/v1/trolleys/imports?mode=CREATE"))
                    .header("Authorization","Bearer "+token).header("Content-Type","multipart/form-data; boundary="+boundary)
                    .POST(HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofByteArray(header),HttpRequest.BodyPublishers.ofFile(large),HttpRequest.BodyPublishers.ofByteArray(footer))).build();
            var res=client.send(req,HttpResponse.BodyHandlers.ofString());
            assertThat(res.statusCode()).as(res.body()).isEqualTo(202);
            var done=settled(json.readTree(res.body()).path("id").asText(),token);
            assertThat(done.path("state").asText()).isEqualTo("READY");
            assertThat(done.path("totalRows").asInt()).isEqualTo(1);
            assertThat(jdbc.queryForObject("select count(*) from trolleys where code=?",Integer.class,code)).isZero();
        } finally { Files.deleteIfExists(large); }
    }
}
