package cn.paperly.identity;

import jakarta.validation.Valid;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import static cn.paperly.identity.AccountImportDtos.*;

@RestController
@RequestMapping("/api/v1/admin/users/import")
public class AccountImportController {
    private final AccountImportService imports;
    private final AccountExcel excel;
    private final CurrentUser current;
    public AccountImportController(AccountImportService imports, AccountExcel excel, CurrentUser current) {
        this.imports = imports; this.excel = excel; this.current = current;
    }
    @GetMapping("/template") public ResponseEntity<byte[]> template() throws IOException {
        current.requireRole("ADMIN");
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("账号导入模板.xlsx", StandardCharsets.UTF_8).build().toString())
                .body(excel.template());
    }
    @PostMapping(value = "/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Preview preview(@RequestParam("file") MultipartFile file) { return imports.preview(file); }
    @PostMapping("/confirm") public Receipt confirm(@Valid @RequestBody ConfirmRequest request) { return imports.confirm(request.previewId()); }
}
