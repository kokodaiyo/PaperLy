package cn.paperly.files;

import org.springframework.core.io.AbstractResource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

@RestController
public class FileController {
    private final ReportFiles files;
    public FileController(ReportFiles files) { this.files = files; }
    @GetMapping("/api/v1/files/{id}")
    public ResponseEntity<AbstractResource> get(@PathVariable UUID id, @RequestParam(defaultValue = "false") boolean download) throws IOException {
        var file = files.authorized(id); var info = file.info();
        // Check availability before headers are committed; Resource supports browser byte-range requests.
        try (var ignored = files.open(file)) { }
        var resource = new AbstractResource() {
            public String getDescription() { return "Private report file"; }
            public long contentLength() { return info.bytes(); }
            public InputStream getInputStream() throws IOException { return files.open(file); }
        };
        String type = switch (info.kind()) {
            case "PDF" -> "application/pdf";
            case "EXCEL" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            default -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        };
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType(type))
                .header(HttpHeaders.CONTENT_DISPOSITION, (download || !info.kind().equals("PDF") ? ContentDisposition.attachment() : ContentDisposition.inline())
                        .filename(info.fileName(), StandardCharsets.UTF_8).build().toString()).body(resource);
    }
}
