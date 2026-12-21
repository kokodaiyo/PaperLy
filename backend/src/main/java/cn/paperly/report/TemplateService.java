package cn.paperly.report;

import cn.paperly.common.ApiException;
import cn.paperly.documents.*;
import cn.paperly.files.ReportFiles;
import cn.paperly.identity.CurrentUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import java.nio.file.*;
import java.util.UUID;

@Service
public class TemplateService implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final ReportFiles files;
    private final CurrentUser current;
    private final Path initial;
    private final boolean summaryWorker;
    public TemplateService(JdbcTemplate jdbc, ReportFiles files, CurrentUser current,
                           @Value("${paperly.report.initial-template:word模版.docx}") String initial,
                           @Value("${paperly.summary.worker-enabled:false}") boolean summaryWorker) {
        this.jdbc = jdbc; this.files = files; this.current = current; this.initial = Path.of(initial);
        this.summaryWorker = summaryWorker;
    }
    @Override @Transactional public void run(ApplicationArguments args) {
        if (summaryWorker) return;
        // Serialize bootstrap across API/worker processes; restarting never replaces an administrator upload.
        jdbc.execute("SELECT pg_advisory_xact_lock(70362911)");
        if (jdbc.queryForObject("SELECT COUNT(*) FROM report_template", Integer.class) > 0) return;
        DocumentInputs.validateTemplate(initial);
        var file = files.save(initial, null, "TEMPLATE", "开题报告模板.docx");
        jdbc.update("INSERT INTO report_template(singleton, file_id) VALUES (true, ?)", file.id());
    }
    public UUID id() { return jdbc.queryForObject("SELECT file_id FROM report_template WHERE singleton", UUID.class); }
    UUID lockCurrentId() { return jdbc.queryForObject("SELECT file_id FROM report_template WHERE singleton FOR SHARE", UUID.class); }
    public ReportFiles.FileInfo get() { current.requireRole("ADMIN"); return files.info(id()); }
    @Transactional public ReportFiles.FileInfo replace(MultipartFile upload) throws Exception {
        var actor = current.requireRole("ADMIN");
        Path tmp = Uploads.word(upload);
        try {
            DocumentInputs.validateTemplate(tmp);
            var saved = files.save(tmp, actor.id(), "TEMPLATE", upload.getOriginalFilename());
            jdbc.update("UPDATE report_template SET file_id = ?, updated_at = clock_timestamp() WHERE singleton", saved.id());
            return saved;
        } finally { Files.deleteIfExists(tmp); }
    }
}
