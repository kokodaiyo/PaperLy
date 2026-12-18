package cn.paperly.jobs;

import cn.paperly.documents.*;
import cn.paperly.files.ReportFiles;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** A separate process claims durable database jobs. No database transaction spans conversion. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name="paperly.worker.enabled",havingValue="true")
public class DocumentWorker {
    private static final Logger log = LoggerFactory.getLogger(DocumentWorker.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final DocumentJobs jobs;
    private final ReportFiles files;
    private final ReportGenerator generator;
    private final Path workRoot;
    private record Claim(UUID id, UUID owner, UUID token, int attempt, String json, String hash) {}
    public DocumentWorker(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, DocumentJobs jobs, ReportFiles files,
                          ObjectMapper mapper, @Value("${paperly.worker.directory:.work/document-worker}") String directory,
                          @Value("${paperly.worker.soffice:soffice}") String soffice,
                          @Value("${paperly.worker.pdf-timeout-seconds:120}") int timeout) {
        this.jdbc=jdbc;this.tx=new TransactionTemplate(transactionManager);this.jobs=jobs;this.files=files;this.workRoot=Path.of(directory);
        this.generator=new ReportGenerator(new TemplateRenderer(),new LibreOfficeConverter(soffice,Duration.ofSeconds(timeout)),mapper);
    }
    @Scheduled(fixedDelayString="${paperly.worker.poll-ms:1500}")
    public void poll() {
        try {
            recover(); Claim claim=claim(); if(claim!=null) process(claim);
        } catch(Exception e) { log.error("Document worker dispatch failed",e); }
    }
    public void recover() {
        jdbc.update("""
                UPDATE document_job SET status=CASE WHEN attempts>=3 THEN 'FAILED' ELSE 'RETRY_WAIT' END,
                available_at=clock_timestamp(), lease_token=NULL, lease_until=NULL,
                completed_at=CASE WHEN attempts>=3 THEN clock_timestamp() ELSE NULL END,
                error_code='WORKER_LEASE_EXPIRED',error_message='工作进程中断，系统已回收任务；达到重试上限后请重新生成'
                WHERE status='RUNNING' AND lease_until < clock_timestamp()
                """);
    }
    private Claim claim() {
        return tx.execute(status -> {
            var ids=jdbc.query("SELECT id FROM document_job WHERE status IN ('QUEUED','RETRY_WAIT') AND available_at<=clock_timestamp() ORDER BY created_at FOR UPDATE SKIP LOCKED LIMIT 1",(rs,n)->rs.getObject(1,UUID.class));
            if(ids.isEmpty())return null;
            UUID token=UUID.randomUUID();
            return jdbc.queryForObject("UPDATE document_job SET status='RUNNING', attempts=attempts+1,lease_token=?,lease_until=clock_timestamp()+interval '180 seconds',error_code=NULL,error_message=NULL WHERE id=? RETURNING *",
                    (rs,n)->new Claim(ids.get(0),rs.getObject("owner_id",UUID.class),token,rs.getInt("attempts"),rs.getString("input_json"),rs.getString("input_hash")),token,ids.get(0));
        });
    }
    private void process(Claim claim) {
        Path work=null;
        var heartbeat=Executors.newSingleThreadScheduledExecutor(r -> {Thread t=new Thread(r,"document-lease");t.setDaemon(true);return t;});
        heartbeat.scheduleAtFixedRate(() -> {
            try { jdbc.update("UPDATE document_job SET lease_until=clock_timestamp()+interval '180 seconds' WHERE id=? AND lease_token=? AND status='RUNNING'",claim.id(),claim.token()); }
            catch(Exception e){log.warn("Document lease refresh failed id={}",claim.id(),e);}
        },20,20,TimeUnit.SECONDS);
        try {
            var snapshot=jobs.decode(claim.json());
            if(!ReportGenerator.FORMAT_VERSION.equals(snapshot.generatorVersion())) throw new DocumentException("GENERATOR_VERSION_CHANGED","排版规则已更新，请重新生成报告");
            if(!jobs.hash(snapshot).equals(claim.hash())) throw new DocumentException("INPUT_SNAPSHOT_MISMATCH","任务输入校验失败，请重新生成");
            Files.createDirectories(workRoot);work=Files.createTempDirectory(workRoot,"attempt-");
            Path input=Files.createDirectory(work.resolve("input"));
            Path template=input.resolve("template.docx");files.copyVerified(snapshot.templateId(),template);
            for(var entry:snapshot.sectionFileIds().entrySet()) {
                if(!ReportData.SECTION_KEYS.contains(entry.getKey()))throw new IllegalStateException("Unknown section in snapshot");
                files.copyVerified(entry.getValue(),input.resolve(entry.getKey()+".docx"));
            }
            var result=generator.generate(template,snapshot.data(),input,work.resolve("output"));
            // The token fences a late worker: after lease recovery its output cannot become the result.
            tx.executeWithoutResult(status -> {
                var valid=jdbc.query("SELECT id FROM document_job WHERE id=? AND lease_token=? AND status='RUNNING' FOR UPDATE",(rs,n)->rs.getObject(1,UUID.class),claim.id(),claim.token());
                if(valid.isEmpty())return;
                var word=files.save(result.word(),claim.owner(),"DOCX","开题报告.docx");
                var pdf=files.save(result.pdf(),claim.owner(),"PDF","开题报告.pdf");
                jdbc.update("UPDATE document_job SET status='SUCCEEDED',word_file_id=?,pdf_file_id=?,pages=?,completed_at=clock_timestamp(),lease_until=NULL,lease_token=NULL WHERE id=? AND lease_token=?",
                        word.id(),pdf.id(),result.pages(),claim.id(),claim.token());
            });
            log.info("Document job completed id={} attempt={}",claim.id(),claim.attempt());
        } catch(Exception e) {
            log.error("Document job failed id={} attempt={}",claim.id(),claim.attempt(),e);
            String code=e instanceof DocumentException d?d.code():"DOCUMENT_SERVICE_UNAVAILABLE";
            String message=e instanceof DocumentException?e.getMessage():"文件存储或文档服务暂时不可用，请检查服务后重试";
            boolean retry=claim.attempt()<3 && (e instanceof java.io.IOException || e instanceof cn.paperly.common.ApiException || Set.of("DOCUMENT_GENERATION_FAILED","DOCUMENT_SERVICE_UNAVAILABLE","PDF_CONVERSION_FAILED","PDF_TIMEOUT","PDF_CONVERSION_TIMEOUT","CONVERTER_UNAVAILABLE","JOB_INTERRUPTED").contains(code));
            jdbc.update("UPDATE document_job SET status=?,error_code=?,error_message=?,available_at=clock_timestamp()+(? * interval '1 second'),completed_at=CASE WHEN ? THEN NULL ELSE clock_timestamp() END,lease_until=NULL,lease_token=NULL WHERE id=? AND lease_token=? AND status='RUNNING'",
                    retry?"RETRY_WAIT":"FAILED",code,message,claim.attempt()*10,retry,claim.id(),claim.token());
        } finally {
            heartbeat.shutdownNow();
            if(work!=null)try(var paths=Files.walk(work)){ for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path); }
            catch(Exception e){log.warn("Cannot clean document workspace",e);}
        }
    }
}
