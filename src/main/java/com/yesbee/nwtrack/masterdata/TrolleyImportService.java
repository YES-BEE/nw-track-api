package com.yesbee.nwtrack.masterdata;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yesbee.nwtrack.auth.AccessPolicy;
import com.yesbee.nwtrack.auth.ModuleAccessService;
import com.yesbee.nwtrack.shared.ApiPage;
import com.yesbee.nwtrack.shared.BusinessRuleException;
import com.yesbee.nwtrack.shared.Pages;
import jakarta.annotation.PreDestroy;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import static com.yesbee.nwtrack.masterdata.TrolleyImportWorkbook.*;

@Service
public class TrolleyImportService {
    private static final Logger log = LoggerFactory.getLogger(TrolleyImportService.class);
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private final NfcAssetService nfc;
    private final AccessPolicy access;
    private final ModuleAccessService modules;
    private final Path directory;
    private final boolean workerEnabled;
    private final TrolleyImportWorkbook workbook = new TrolleyImportWorkbook();
    private final AtomicBoolean busy = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        var thread = new Thread(r, "trolley-import"); thread.setDaemon(true); return thread;
    });
    private final Map<UUID, Jwt> confirmations = new ConcurrentHashMap<>();

    public TrolleyImportService(JdbcTemplate jdbc, ObjectMapper json, TransactionTemplate transactions,
            NfcAssetService nfc, AccessPolicy access, ModuleAccessService modules,
            @Value("${nwtrack.imports.directory:./data/trolley-imports}") String directory,
            @Value("${nwtrack.imports.enabled:true}") boolean workerEnabled) throws IOException {
        this.jdbc=jdbc; this.json=json; this.transactions=transactions; this.nfc=nfc;
        this.access=access; this.modules=modules; this.directory=Path.of(directory).toAbsolutePath().normalize();
        this.workerEnabled=workerEnabled;
        Files.createDirectories(this.directory);
    }

    /** The supported installation runs one API instance; interrupted work is safely reviewable again. */
    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        if (!workerEnabled) return;
        jdbc.update("update trolley_imports set state='QUEUED',processed_rows=0 where state='PROCESSING'");
        jdbc.update("update trolley_imports set state='READY',message='Import interrupted before commit. Review and confirm again.' where state in ('CONFIRM_REQUESTED','COMMITTING')");
        jdbc.update("update trolley_imports set state='FAILED',message='Upload interrupted. Upload the Excel file again.' where state='UPLOADING'");
    }

    public Map<String,Object> upload(MultipartFile file, String mode) throws IOException {
        if (!workerEnabled) throw new BusinessRuleException("IMPORT_DISABLED","Excel imports are disabled on this instance.");
        checkUpload(file.getOriginalFilename(), file.getSize());
        if (!Set.of("CREATE","MATCH").contains(mode)) throw new IllegalArgumentException("Choose CREATE or MATCH import mode.");
        UUID owner=access.actor(), id=UUID.randomUUID();
        if ("MATCH".equals(mode)) tagRights();
        if (Files.getFileStore(directory).getUsableSpace() < file.getSize()*2+500_000_000L)
            throw new BusinessRuleException("IMPORT_STORAGE_FULL","Not enough temporary disk space. Try again after existing imports finish.");
        transactions.executeWithoutResult(s -> {
            jdbc.execute("select pg_advisory_xact_lock(730034)");
            if (jdbc.queryForObject("select count(*) from trolley_imports where owner_id=? and state in ('UPLOADING','QUEUED','PROCESSING','CONFIRM_REQUESTED','COMMITTING')",Integer.class,owner)>=3)
                throw new BusinessRuleException("IMPORT_BUSY","Wait for your other imports to finish.");
            if (jdbc.queryForObject("select coalesce(sum(file_bytes),0) from trolley_imports where state in ('UPLOADING','QUEUED','PROCESSING')",Long.class)+file.getSize()>5_000_000_000L)
                throw new BusinessRuleException("IMPORT_BUSY","The import queue is full. Try again later.");
            String name=Objects.toString(file.getOriginalFilename(),"fleet.xlsx").replace('\\','/');
            name=name.substring(name.lastIndexOf('/')+1);
            jdbc.update("insert into trolley_imports(id,owner_id,filename,mode,state,file_bytes) values (?,?,?,?,'UPLOADING',?)",id,owner,name.substring(0,Math.min(255,name.length())),mode,file.getSize());
        });
        try {
            file.transferTo(source(id));
            jdbc.update("update trolley_imports set state='QUEUED' where id=?",id);
        } catch (Exception e) {
            jdbc.update("update trolley_imports set state='FAILED',message='Upload could not be saved. Upload again.' where id=?",id);
            Files.deleteIfExists(source(id));
            throw e;
        }
        return status(id);
    }

    private Path source(UUID id) { return directory.resolve(id+".xlsx"); }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    private List<Issue> issues(Object value) {
        try { return json.readValue(value.toString(),new TypeReference<List<Issue>>(){}); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    private Map<String,Object> owned(UUID id) {
        var rows=jdbc.queryForList("select * from trolley_imports where id=?",id);
        if (rows.isEmpty()) throw new BusinessRuleException("IMPORT_NOT_FOUND","Import not found.");
        var row=rows.getFirst();
        if (!access.actor().equals(row.get("owner_id"))) throw new AccessDeniedException("This import belongs to another user.");
        if (Boolean.TRUE.equals(jdbc.queryForObject("select expires_at<now() and state<>'COMMITTED' from trolley_imports where id=?",Boolean.class,id)))
            throw new BusinessRuleException("IMPORT_EXPIRED","This preview expired. Upload the Excel file again.");
        return row;
    }
    private void tagRights() {
        modules.requireAny("tags");
        access.asset("TROLLEY",UUID.randomUUID()); // Same global-asset guard as manual trolley NFC assignment.
    }
    private void commitRights(UUID id) {
        modules.requireAny("trolleys");
        if (jdbc.queryForObject("select mode='MATCH' or exists(select 1 from trolley_import_rows where import_id=? and (btrim(uid)<>'' or btrim(tag_name)<>'')) from trolley_imports where id=?",Boolean.class,id,id)) tagRights();
    }

    public Map<String,Object> status(UUID id) {
        var batch=owned(id);
        var counts=jdbc.queryForMap("select count(*) total,count(*) filter(where issues<>'[]'::jsonb) errors,count(*) filter(where uid<>'' or tag_id is not null) tagged,count(*) filter(where uid<>'' and tag_id is null) registered,count(*) filter(where unchanged) unchanged from trolley_import_rows where import_id=?",id);
        var result=new LinkedHashMap<String,Object>();
        String state=batch.get("state").toString();
        if (Set.of("QUEUED","UPLOADING","CONFIRM_REQUESTED").contains(state)) state="CONFIRM_REQUESTED".equals(state)?"COMMITTING":"PROCESSING";
        result.put("id",id); result.put("filename",batch.get("filename")); result.put("mode",batch.get("mode"));
        result.put("state",state); result.put("revision",batch.get("revision")); result.put("message",batch.get("message"));
        result.put("processedRows",batch.get("processed_rows")); result.put("totalRows",counts.get("total")); result.put("errorRows",counts.get("errors"));
        result.put("readyRows",((Number)counts.get("total")).longValue()-((Number)counts.get("errors")).longValue());
        result.put("plannedCreated","CREATE".equals(batch.get("mode"))?counts.get("total"):0);
        result.put("plannedTagged",counts.get("tagged")); result.put("plannedRegistered",counts.get("registered"));
        result.put("createdAt",batch.get("created_at")); result.put("completedAt",batch.get("completed_at"));
        result.put("operator",jdbc.queryForObject("select display_name from users where id=?",String.class,batch.get("owner_id")));
        if ("COMMITTED".equals(state)) {
            try { result.putAll(json.readValue(batch.get("result").toString(),new TypeReference<Map<String,Object>>(){})); }
            catch (JsonProcessingException e) { throw new IllegalStateException(e); }
        }
        return result;
    }

    public ApiPage<Map<String,Object>> rows(UUID id, String filter, String errorCode) {
        owned(id);
        if (!Set.of("all","errors","ready").contains(filter)) throw new IllegalArgumentException("Choose all, errors or ready rows.");
        String condition=switch(filter) { case "errors" -> " and issues<>'[]'::jsonb"; case "ready" -> " and issues='[]'::jsonb"; default -> ""; };
        var args=new ArrayList<Object>(); args.add(id);
        if (errorCode!=null&&!errorCode.isBlank()) { condition+=" and exists(select 1 from jsonb_array_elements(issues) issue where issue->>'code'=?)"; args.add(errorCode); }
        return Pages.query(jdbc,"select row_number as \"rowNumber\",code,tag_name as \"tagName\",uid,issues from trolley_import_rows where import_id=?"+condition+" order by row_number",args.toArray())
                .map(row -> { row.put("issues",issues(row.get("issues"))); return row; });
    }

    public Iterable<InputRow> report(UUID id) {
        var batch=owned(id);
        if (Set.of("UPLOADING","QUEUED","PROCESSING","COMMITTING","CONFIRM_REQUESTED").contains(batch.get("state")))
            throw new BusinessRuleException("IMPORT_BUSY","Wait for validation or import to finish before downloading.");
        return () -> new Iterator<>() {
            int after=0, index=0;
            List<Map<String,Object>> page=List.of();
            public boolean hasNext() {
                if (index<page.size()) return true;
                page=jdbc.queryForList("select row_number,code,tag_name,uid,issues from trolley_import_rows where import_id=? and row_number>? order by row_number limit 500",id,after);
                index=0; return !page.isEmpty();
            }
            public InputRow next() {
                if (!hasNext()) throw new NoSuchElementException();
                var r=page.get(index++); after=((Number)r.get("row_number")).intValue();
                return new InputRow(after,r.get("code").toString(),r.get("tag_name").toString(),r.get("uid").toString(),issues(r.get("issues")));
            }
        };
    }

    public boolean confirm(UUID id, int revision, Jwt token) {
        owned(id); commitRights(id);
        return Boolean.TRUE.equals(transactions.execute(s -> {
            var batch=jdbc.queryForMap("select * from trolley_imports where id=? for update",id);
            if ("COMMITTED".equals(batch.get("state"))) return true;
            if (Set.of("COMMITTING","CONFIRM_REQUESTED").contains(batch.get("state"))) return false;
            if (!"READY".equals(batch.get("state")) || ((Number)batch.get("revision")).intValue()!=revision)
                throw new BusinessRuleException("IMPORT_NOT_READY","Resolve every error and review the latest preview before confirming.");
            confirmations.put(id,token);
            jdbc.update("update trolley_imports set state='CONFIRM_REQUESTED',message=null where id=?",id);
            return false;
        }));
    }

    @Scheduled(fixedDelay=1000)
    public void dispatch() {
        if (!workerEnabled) return;
        if (!busy.compareAndSet(false,true)) return;
        worker.execute(() -> {
            try {
                cleanup();
                var batch=transactions.execute(s -> {
                    var list=jdbc.queryForList("select * from trolley_imports where state in ('QUEUED','CONFIRM_REQUESTED') and expires_at>now() order by created_at for update skip locked limit 1");
                    if (list.isEmpty()) return null;
                    var row=list.getFirst();
                    jdbc.update("update trolley_imports set state=? where id=?","QUEUED".equals(row.get("state"))?"PROCESSING":"COMMITTING",row.get("id"));
                    return row;
                });
                if (batch==null) return;
                UUID id=(UUID)batch.get("id");
                if ("QUEUED".equals(batch.get("state"))) parse(id);
                else apply(id);
            } catch (Exception e) { log.error("Trolley import worker failed",e); }
            finally { SecurityContextHolder.clearContext(); busy.set(false); }
        });
    }

    private void parse(UUID id) {
        try {
            jdbc.update("delete from trolley_import_rows where import_id=?",id);
            var buffer=new ArrayList<InputRow>(500);
            workbook.read(source(id),row -> { buffer.add(row); if(buffer.size()==500) { stage(id,buffer); buffer.clear(); } },directory);
            stage(id,buffer);
            if (jdbc.queryForObject("select count(*) from trolley_import_rows where import_id=?",Integer.class,id)==0)
                throw new IllegalArgumentException("The Data worksheet contains no trolley rows.");
            validate(id);
        } catch (Exception e) {
            log.warn("Workbook validation failed for {}",id,e);
            String message=e instanceof IllegalArgumentException ? e.getMessage() : "Unable to read this Excel workbook. Use an unencrypted .xlsx template with values entered as text.";
            jdbc.update("update trolley_imports set state='FAILED',message=? where id=?",message,id);
        } finally {
            try { Files.deleteIfExists(source(id)); } catch(IOException e) { log.warn("Unable to remove import temporary file {}",id); }
        }
    }
    private void stage(UUID id, List<InputRow> rows) {
        if (rows.isEmpty()) return;
        jdbc.batchUpdate("insert into trolley_import_rows(import_id,row_number,code,tag_name,uid,base_issues,issues) values (?,?,?,?,?,?::jsonb,?::jsonb)",rows,500,(ps,row)-> {
            ps.setObject(1,id); ps.setInt(2,row.rowNumber()); ps.setString(3,row.code()); ps.setString(4,row.tagName()); ps.setString(5,row.uid());
            ps.setString(6,encode(row.issues())); ps.setString(7,encode(row.issues()));
        });
        jdbc.update("update trolley_imports set processed_rows=processed_rows+? where id=?",rows.size(),id);
    }

    private static void issue(List<Issue> errors,String field,String code,String message,String correction) { errors.add(new Issue(field,code,message,correction)); }
    private static String norm(Object value) { return Objects.toString(value,"").trim().toUpperCase(Locale.ROOT); }
    private void duplicates(UUID id, String expression, String field, String condition) {
        String sql="""
                update trolley_import_rows r set issues=r.issues || jsonb_build_array(jsonb_build_object(
                'field',?::text,'code','DUPLICATE_IN_FILE','message','Value repeated in this file (Excel rows '||d.first_row||' to '||d.last_row||').',
                'correction','Keep one row for each trolley and physical tag; correct the other rows.'))
                from (select %s value,min(row_number) first_row,max(row_number) last_row from trolley_import_rows
                where import_id=? and (%s) group by %s having count(*)>1) d
                where r.import_id=? and %s=d.value
                """.formatted(expression,condition,expression,expression.replace("code","r.code").replace("tag_name","r.tag_name").replace("uid","r.uid"));
        jdbc.update(sql,field,id,id);
    }
    private void validate(UUID id) {
        String mode=jdbc.queryForObject("select mode from trolley_imports where id=?",String.class,id);
        jdbc.update("update trolley_import_rows set issues=base_issues,tag_id=null,trolley_id=null,unchanged=false where import_id=?",id);
        duplicates(id,"upper(btrim(code))","Trolley Code","btrim(code)<>''");
        duplicates(id,"upper(btrim(uid))","Physical Tag UID","btrim(uid)<>''");
        duplicates(id,"lower(btrim(coalesce(nullif(btrim(tag_name),''),code)))","Tag Name","btrim(uid)<>'' or btrim(tag_name)<>''");
        int after=0;
        while (true) {
            String match="MATCH".equals(mode)?"lower(n.name)=lower(btrim(coalesce(nullif(btrim(r.tag_name),''),r.code))) and n.status='ACTIVE'":"n.uid=upper(btrim(r.uid)) and btrim(r.uid)<>''";
            var rows=jdbc.queryForList("""
                    select r.*,t.id existing_trolley,t.active trolley_active,tag.id resolved_tag,tag.name resolved_name,
                    tag.uid resolved_uid,tag.status tag_status,tag.active tag_assigned,tag.trolley_id tag_trolley,tag.matches,
                    exists(select 1 from nfc_tags named where lower(named.name)=lower(btrim(coalesce(nullif(btrim(r.tag_name),''),r.code)))
                      and named.enabled and named.id is distinct from tag.id) name_taken,
                    exists(select 1 from nfc_tags assigned where assigned.trolley_id=t.id and assigned.active and assigned.id is distinct from tag.id) trolley_tagged
                    from trolley_import_rows r left join trolleys t on t.code=upper(btrim(r.code))
                    left join lateral(select n.*,count(*) over() matches from nfc_tags n where %s
                        order by (n.status='ACTIVE') desc,n.id limit 1) tag on true
                    where r.import_id=? and r.row_number>? order by r.row_number limit 500
                    """.formatted(match),id,after);
            if (rows.isEmpty()) break;
            var updates=new ArrayList<Object[]>();
            for (var row:rows) {
                String code=norm(row.get("code")), uid=norm(row.get("uid")), name=Objects.toString(row.get("tag_name"),"").trim();
                var errors=new ArrayList<>(issues(row.get("issues")));
                if (code.isEmpty()||code.length()>80) issue(errors,"Trolley Code","INVALID_CODE","Trolley code is required and must be at most 80 characters.","Enter one trolley code as text.");
                if(name.length()>150) issue(errors,"Tag Name","INVALID_NAME","Tag name exceeds 150 characters.","Shorten the tag name.");
                if(uid.length()>128) issue(errors,"Physical Tag UID","INVALID_UID","Physical UID exceeds 128 characters.","Enter the original physical UID as text.");
                boolean unchanged=false;
                if ("CREATE".equals(mode)) {
                    if (row.get("existing_trolley")!=null) issue(errors,"Trolley Code","TROLLEY_EXISTS","Trolley code already exists (active or inactive).","Remove this row or enter a new trolley code.");
                    if (!name.isEmpty()&&uid.isEmpty()) issue(errors,"Physical Tag UID","UID_REQUIRED","A tag name was supplied without its physical UID.","Enter the physical UID or leave both tag fields empty.");
                    if (!uid.isEmpty()&&row.get("resolved_tag")!=null&&!Objects.toString(row.get("resolved_name")).equalsIgnoreCase(name.isEmpty()?code:name))
                        issue(errors,"Tag Name","TAG_IDENTITY_CONFLICT","The registered UID has a different tag name.","Use the registered tag name after checking the physical tag.");
                    if (!uid.isEmpty()&&Boolean.TRUE.equals(row.get("name_taken"))) issue(errors,"Tag Name","TAG_NAME_EXISTS","The tag name is registered to another UID.","Check the registered name and physical UID pair.");
                } else {
                    if (row.get("existing_trolley")==null) issue(errors,"Trolley Code","TROLLEY_NOT_FOUND","Trolley code was not found.","Create the trolley first or correct its code.");
                    else if (!Boolean.TRUE.equals(row.get("trolley_active"))) issue(errors,"Trolley Code","TROLLEY_INACTIVE","The trolley is inactive.","Restore it through trolley configuration before matching tags.");
                    if (row.get("resolved_tag")==null) issue(errors,"Tag Name","TAG_NOT_FOUND","No registered tag matches this name.","Register the physical tag first or correct the name.");
                    if (!uid.isEmpty()&&!uid.equals(norm(row.get("resolved_uid")))) issue(errors,"Physical Tag UID","TAG_IDENTITY_CONFLICT","UID does not match the registered tag name.","Check the physical tag and correct the UID.");
                    if (Boolean.TRUE.equals(row.get("trolley_tagged"))) issue(errors,"Trolley Code","TROLLEY_ALREADY_TAGGED","Trolley has a different tag assigned.","Use the existing manual replacement workflow.");
                    unchanged=Boolean.TRUE.equals(row.get("tag_assigned"))&&Objects.equals(row.get("existing_trolley"),row.get("tag_trolley"));
                }
                if(row.get("resolved_tag")!=null) {
                    if (!"ACTIVE".equals(row.get("tag_status"))) issue(errors,"Physical Tag UID","TAG_DISABLED","The registered tag is not usable.","Choose a usable registered physical tag.");
                    if (((Number)row.get("matches")).intValue()>1 && "MATCH".equals(mode)) issue(errors,"Tag Name","AMBIGUOUS_TAG","Multiple registered tags match this name.","Correct the tag names before matching.");
                    if (Boolean.TRUE.equals(row.get("tag_assigned"))&&!unchanged) issue(errors,"Physical Tag UID","TAG_ASSIGNED","The registered tag is already assigned.","Verify the physical tag. Use manual reassignment if intended.");
                }
                updates.add(new Object[]{encode(errors),row.get("existing_trolley"),row.get("resolved_tag"),unchanged,id,row.get("row_number")});
                after=((Number)row.get("row_number")).intValue();
            }
            jdbc.batchUpdate("update trolley_import_rows set issues=?::jsonb,trolley_id=?,tag_id=?,unchanged=? where import_id=? and row_number=?",updates);
        }
        jdbc.update("update trolley_imports set state=case when exists(select 1 from trolley_import_rows where import_id=? and issues<>'[]'::jsonb) then 'NEEDS_CORRECTION' else 'READY' end,revision=revision+1,message=null where id=?",id,id);
    }

    private void apply(UUID id) {
        Jwt token=confirmations.remove(id);
        if(token==null) { jdbc.update("update trolley_imports set state='READY',message='Review and confirm again.' where id=?",id); return; }
        var context=SecurityContextHolder.createEmptyContext(); context.setAuthentication(new JwtAuthenticationToken(token)); SecurityContextHolder.setContext(context);
        try {
            transactions.executeWithoutResult(s -> {
                jdbc.queryForMap("select id from trolley_imports where id=? for update",id);
                owned(id); commitRights(id);
                // Lock existing resources before revalidation; unique indexes guard newly inserted identities.
                jdbc.query("select id from nfc_tags where id in(select tag_id from trolley_import_rows where import_id=?) order by id for update", rs -> {},id);
                jdbc.query("select id from trolleys where id in(select trolley_id from trolley_import_rows where import_id=?) order by id for update", rs -> {},id);
                validate(id);
                if (jdbc.queryForObject("select count(*) from trolley_import_rows where import_id=? and issues<>'[]'::jsonb",Integer.class,id)>0) return;
                String mode=jdbc.queryForObject("select mode from trolley_imports where id=?",String.class,id);
                int created=0,registered=0,tagged=0,unchanged=0,after=0;
                while(true) {
                    var rows=jdbc.queryForList("select * from trolley_import_rows where import_id=? and row_number>? order by row_number limit 500",id,after);
                    if(rows.isEmpty()) break;
                    for(var row:rows) {
                        after=((Number)row.get("row_number")).intValue();
                        if(Boolean.TRUE.equals(row.get("unchanged"))) { unchanged++; continue; }
                        UUID trolley=(UUID)row.get("trolley_id"),tag=(UUID)row.get("tag_id");
                        String code=norm(row.get("code")),uid=norm(row.get("uid")),name=Objects.toString(row.get("tag_name"),"").trim();
                        if("CREATE".equals(mode)) { trolley=UUID.randomUUID(); jdbc.update("insert into trolleys(id,code) values (?,?)",trolley,code); created++; }
                        if(!uid.isEmpty()||tag!=null) {
                            if(tag==null) { tag=UUID.randomUUID(); jdbc.update("insert into nfc_tags(id,uid,name,active) values (?,?,?,false)",tag,uid,name.isEmpty()?code:name); registered++; }
                            access.tag(tag); access.asset("TROLLEY",trolley);
                            nfc.assign(tag,"TROLLEY",trolley,access.actor(),"Excel import "+id); tagged++;
                        }
                    }
                }
                var result=Map.of("created",created,"registered",registered,"tagged",tagged,"unchanged",unchanged);
                jdbc.update("insert into audit_log(actor_id,action,object_type,object_id,outcome,detail) values (?,'TROLLEY_EXCEL_IMPORT','TROLLEY_IMPORT',?,'SUCCESS',?::jsonb)",access.actor(),id,encode(result));
                jdbc.update("update trolley_imports set state='COMMITTED',result=?::jsonb,completed_at=now(),message=null where id=?",encode(result),id);
            });
        } catch(Exception e) {
            log.warn("Import confirmation rolled back for {}",id,e);
            transactions.executeWithoutResult(s -> {
                jdbc.queryForObject("select id from trolley_imports where id=? for update",UUID.class,id);
                validate(id);
                jdbc.update("update trolley_imports set state='NEEDS_CORRECTION',message=? where id=?",
                        e instanceof AccessDeniedException?"Access changed. Nothing was imported. Contact your administrator.":"The batch could not be committed. Nothing was imported. Review the latest validation and upload corrections or retry.",id);
            });
        } finally { SecurityContextHolder.clearContext(); }
    }

    public Map<String,Object> summary() {
        return jdbc.queryForMap("""
                select count(*) total,
                count(*) filter(where t.active and not exists(select 1 from lot_trolley_assignments a where a.trolley_id=t.id and a.released_at is null)) available,
                count(*) filter(where t.active and exists(select 1 from lot_trolley_assignments a where a.trolley_id=t.id and a.released_at is null)) occupied,
                count(*) filter(where not t.active) inactive,
                count(*) filter(where exists(select 1 from nfc_tags n where n.trolley_id=t.id and n.active and n.status='ACTIVE')) tagged,
                count(*) filter(where not exists(select 1 from nfc_tags n where n.trolley_id=t.id and n.active and n.status='ACTIVE')) as "pendingUid"
                from trolleys t
                """);
    }
    private void cleanup() {
        var expired=jdbc.queryForList("select id from trolley_imports where expires_at<now() and state not in ('COMMITTED','EXPIRED','COMMITTING','CONFIRM_REQUESTED') limit 10",UUID.class);
        for(UUID id:expired) {
            jdbc.update("delete from trolley_import_rows where import_id=?",id);
            jdbc.update("update trolley_imports set state='EXPIRED',message='Preview expired. Upload again.' where id=?",id);
            try { Files.deleteIfExists(source(id)); } catch(IOException e) { log.warn("Cannot clean import file {}",id); }
        }
        jdbc.update("delete from trolley_import_rows where import_id in(select id from trolley_imports where state='COMMITTED' and expires_at<now())");
    }
    @PreDestroy public void stop() { worker.shutdownNow(); }
}
