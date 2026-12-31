package com.yesbee.nwtrack.masterdata;

import com.yesbee.nwtrack.shared.ApiPage;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
@RequestMapping("/api/v1/trolleys")
@PreAuthorize("isAuthenticated()")
public class TrolleyImportController {
    private final TrolleyImportService imports;
    private final TrolleyImportWorkbook workbook=new TrolleyImportWorkbook();
    public TrolleyImportController(TrolleyImportService imports) { this.imports=imports; }
    public record Confirmation(int revision) {}
    private ResponseEntity<StreamingResponseBody> excel(String filename,StreamingResponseBody body) {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(filename).build().toString())
                .header(HttpHeaders.CACHE_CONTROL,"no-store")
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")).body(body);
    }
    @GetMapping("/imports/template") public ResponseEntity<StreamingResponseBody> template() { return excel("trolley-import-template.xlsx",workbook::template); }
    @PostMapping(value="/imports",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String,Object>> upload(@RequestParam MultipartFile file,@RequestParam(defaultValue="CREATE") String mode) throws IOException {
        return ResponseEntity.accepted().body(imports.upload(file,mode));
    }
    @GetMapping("/imports/{id}") public Map<String,Object> status(@PathVariable UUID id) { return imports.status(id); }
    @GetMapping("/imports/{id}/rows") public ApiPage<Map<String,Object>> rows(@PathVariable UUID id,
            @RequestParam(defaultValue="all") String filter,@RequestParam(required=false) String errorCode) { return imports.rows(id,filter,errorCode); }
    @GetMapping("/imports/{id}/report") public ResponseEntity<StreamingResponseBody> report(@PathVariable UUID id) {
        var rows=imports.report(id); return excel("trolley-validation-"+id+".xlsx",output -> workbook.write(output,rows));
    }
    @PostMapping("/imports/{id}/confirm") public ResponseEntity<Map<String,Object>> confirm(@PathVariable UUID id,
            @RequestBody Confirmation confirmation,@AuthenticationPrincipal Jwt token) {
        boolean done=imports.confirm(id,confirmation.revision(),token);
        return ResponseEntity.status(done?HttpStatus.OK:HttpStatus.ACCEPTED).body(imports.status(id));
    }
    @GetMapping("/summary") public Map<String,Object> summary() { return imports.summary(); }
}
