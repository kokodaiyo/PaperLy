package cn.paperly.jobs;

import cn.paperly.common.ApiException;
import cn.paperly.documents.DocumentException;
import cn.paperly.documents.LibreOfficeConverter;
import cn.paperly.documents.ReportData;
import cn.paperly.documents.ReportGenerator;
import cn.paperly.documents.TemplateRenderer;
import cn.paperly.files.ReportFiles;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "paperly.worker.enabled", havingValue = "true")
public class DocumentWorker {
    private static final Logger log = LoggerFactory.getLogger(DocumentWorker.class);
    private static final Set<String> RETRYABLE_ERRORS = Set.of(
            "DOCUMENT_GENERATION_FAILED", "DOCUMENT_SERVICE_UNAVAILABLE", "PDF_CONVERSION_FAILED",
            "PDF_TIMEOUT", "PDF_CONVERSION_TIMEOUT", "CONVERTER_UNAVAILABLE", "JOB_INTERRUPTED");

    private record Claim(UUID id, UUID owner, UUID token, int attempt, String json, String hash) {}
    private record OutputKeys(UUID word, UUID pdf) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final DocumentJobs jobs;
    private final DocumentOutbox outbox;
    private final ReportFiles files;
    private final ReportGenerator generator;
    private final Path workRoot;
    private final int leaseSeconds;
    private final int heartbeatSeconds;

    DocumentWorker(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, DocumentJobs jobs,
                   DocumentOutbox outbox, ReportFiles files, ObjectMapper mapper,
                   @Value("${paperly.worker.directory:.work/document-worker}") String directory,
                   @Value("${paperly.worker.soffice:soffice}") String soffice,
                   @Value("${paperly.worker.pdf-timeout-seconds:120}") int timeout,
                   @Value("${paperly.worker.lease-seconds:180}") int leaseSeconds,
                   @Value("${paperly.worker.heartbeat-seconds:20}") int heartbeatSeconds) {
        if (heartbeatSeconds < 1 || leaseSeconds <= heartbeatSeconds) {
            throw new IllegalArgumentException("Document lease must be longer than its heartbeat interval");
        }
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.jobs = jobs;
        this.outbox = outbox;
        this.files = files;
        this.generator = new ReportGenerator(new TemplateRenderer(), new LibreOfficeConverter(soffice, Duration.ofSeconds(timeout)), mapper);
        this.workRoot = Path.of(directory);
        this.leaseSeconds = leaseSeconds;
        this.heartbeatSeconds = heartbeatSeconds;
    }

    @RabbitListener(queues = DocumentDispatch.QUEUE, concurrency = "${paperly.worker.concurrency:1}", ackMode = "AUTO")
    public void receive(String body) {
        UUID id;
        try {
            id = UUID.fromString(body);
        } catch (IllegalArgumentException error) {
            throw new AmqpRejectAndDontRequeueException("Invalid document job identifier", error);
        }
        try {
            Claim claim = claim(id);
            if (claim != null) process(claim);
            // The listener confirms delivery on return, after any state transition commits.
        } catch (RuntimeException error) {
            // Leave the message unconfirmed and slow redelivery while durable state is unavailable.
            try { Thread.sleep(1000); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            throw error;
        }
    }

    @Scheduled(fixedDelayString = "${paperly.worker.recovery-ms:2000}")
    public void recover() {
        transactions.executeWithoutResult(status -> {
            var retries = jdbc.queryForList("""
                    WITH expired AS (
                        SELECT id FROM document_job WHERE status = 'RUNNING' AND lease_until <= statement_timestamp()
                        ORDER BY lease_until LIMIT 64 FOR UPDATE SKIP LOCKED
                    ), recovered AS (
                        UPDATE document_job j SET status = CASE WHEN attempts >= 3 THEN 'FAILED' ELSE 'RETRY_WAIT' END,
                            available_at = clock_timestamp() + (attempts * interval '10 seconds'),
                            lease_token = NULL, lease_until = NULL,
                            completed_at = CASE WHEN attempts >= 3 THEN clock_timestamp() END,
                            error_code = 'WORKER_LEASE_EXPIRED',
                            error_message = '工作进程中断，系统已回收任务；达到重试上限后请重新生成'
                        FROM expired WHERE j.id = expired.id RETURNING j.id, j.status
                    )
                    SELECT id FROM recovered WHERE status = 'RETRY_WAIT'
                    """, UUID.class);
            retries.forEach(outbox::enqueue);
        });
    }

    private Claim claim(UUID id) {
        UUID token = UUID.randomUUID();
        var claims = jdbc.query("""
                UPDATE document_job SET status = 'RUNNING', attempts = attempts + 1,
                    lease_token = ?, lease_until = clock_timestamp() + (? * interval '1 second'),
                    started_at = clock_timestamp(), error_code = NULL, error_message = NULL
                WHERE id = ? AND status IN ('QUEUED', 'RETRY_WAIT') AND available_at <= clock_timestamp() AND attempts < 3
                RETURNING owner_id, attempts, input_json, input_hash
                """, (rs, row) -> new Claim(id, rs.getObject("owner_id", UUID.class), token,
                rs.getInt("attempts"), rs.getString("input_json"), rs.getString("input_hash")), token, leaseSeconds, id);
        return claims.isEmpty() ? null : claims.get(0);
    }

    private void process(Claim claim) {
        Path work = null;
        var heartbeat = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "document-lease");
            thread.setDaemon(true);
            return thread;
        });
        heartbeat.scheduleAtFixedRate(() -> renew(claim), heartbeatSeconds, heartbeatSeconds, TimeUnit.SECONDS);
        try {
            long start = System.nanoTime();
            var snapshot = jobs.decode(claim.json());
            if (!ReportGenerator.FORMAT_VERSION.equals(snapshot.generatorVersion())) {
                throw new DocumentException("GENERATOR_VERSION_CHANGED", "排版规则已更新，请重新生成报告");
            }
            if (!jobs.hash(snapshot).equals(claim.hash())) {
                throw new DocumentException("INPUT_SNAPSHOT_MISMATCH", "任务输入校验失败，请重新生成");
            }
            Files.createDirectories(workRoot);
            work = Files.createTempDirectory(workRoot, "attempt-");
            Path input = Files.createDirectory(work.resolve("input"));
            Path template = input.resolve("template.docx");
            files.copyVerified(snapshot.templateId(), template);
            for (var entry : snapshot.sectionFileIds().entrySet()) {
                if (!ReportData.SECTION_KEYS.contains(entry.getKey())) throw new IllegalStateException("Unknown section in snapshot");
                files.copyVerified(entry.getValue(), input.resolve(entry.getKey() + ".docx"));
            }
            long inputsReady = System.nanoTime();
            var result = generator.generate(template, snapshot.data(), input, work.resolve("output"));
            long generated = System.nanoTime();
            var keys = reserveOutputs(claim);
            if (keys == null) return;
            var word = files.stageOutput(result.word(), "DOCX", "开题报告.docx", keys.word());
            var pdf = files.stageOutput(result.pdf(), "PDF", "开题报告.pdf", keys.pdf());
            if (complete(claim, keys, word, pdf, result.pages())) {
                log.info("Document job completed id={} attempt={} inputMs={} generationMs={} wordMs={} pdfMs={} outputMs={}",
                        claim.id(), claim.attempt(), millisSince(start, inputsReady),
                        millisSince(inputsReady, generated), result.wordMillis(), result.pdfMillis(),
                        millisSince(generated, System.nanoTime()));
            }
        } catch (Exception error) {
            log.error("Document job failed id={} attempt={}", claim.id(), claim.attempt(), error);
            fail(claim, error);
        } finally {
            heartbeat.shutdownNow();
            if (work != null) removeWorkspace(work);
        }
    }

    private void renew(Claim claim) {
        try {
            jdbc.update("""
                    UPDATE document_job SET lease_until = clock_timestamp() + (? * interval '1 second')
                    WHERE id = ? AND lease_token = ? AND status = 'RUNNING' AND lease_until > clock_timestamp()
                    """, leaseSeconds, claim.id(), claim.token());
        } catch (RuntimeException error) {
            log.warn("Document lease refresh failed id={}", claim.id(), error);
        }
    }

    private OutputKeys reserveOutputs(Claim claim) {
        var keys = new OutputKeys(UUID.randomUUID(), UUID.randomUUID());
        int reserved = jdbc.update("""
                INSERT INTO document_output_upload(object_key, job_id, lease_token)
                SELECT keys.object_key, j.id, j.lease_token
                FROM document_job j CROSS JOIN (VALUES (?::uuid), (?::uuid)) AS keys(object_key)
                WHERE j.id = ? AND j.lease_token = ? AND j.status = 'RUNNING' AND j.lease_until > clock_timestamp()
                """, keys.word(), keys.pdf(), claim.id(), claim.token());
        return reserved == 2 ? keys : null;
    }

    private boolean complete(Claim claim, OutputKeys keys, ReportFiles.Stored word, ReportFiles.Stored pdf, int pages) {
        return Boolean.TRUE.equals(transactions.execute(status -> {
            boolean ownsJob = !jdbc.queryForList("""
                    SELECT id FROM document_job WHERE id = ? AND lease_token = ?
                      AND status = 'RUNNING' AND lease_until > clock_timestamp() FOR UPDATE
                    """, UUID.class, claim.id(), claim.token()).isEmpty();
            if (!ownsJob) return false;
            int staged = jdbc.update("""
                    DELETE FROM document_output_upload WHERE job_id = ? AND lease_token = ? AND object_key IN (?, ?)
                      AND NOT discarding
                    """, claim.id(), claim.token(), keys.word(), keys.pdf());
            if (staged != 2) throw new IllegalStateException("Missing staged document outputs");
            files.record(word, claim.owner());
            files.record(pdf, claim.owner());
            jdbc.update("""
                    UPDATE document_job SET status = 'SUCCEEDED', word_file_id = ?, pdf_file_id = ?, pages = ?,
                        completed_at = clock_timestamp(), lease_until = NULL, lease_token = NULL WHERE id = ?
                    """, word.info().id(), pdf.info().id(), pages, claim.id());
            return true;
        }));
    }

    private void fail(Claim claim, Exception error) {
        String code = error instanceof DocumentException document ? document.code() : "DOCUMENT_SERVICE_UNAVAILABLE";
        String message = error instanceof DocumentException ? error.getMessage() : "文件存储或文档服务暂时不可用，请稍后重试";
        boolean retry = claim.attempt() < 3 &&
                (error instanceof IOException || error instanceof ApiException || RETRYABLE_ERRORS.contains(code));
        transactions.executeWithoutResult(status -> {
            int changed = jdbc.update("""
                    UPDATE document_job SET status = ?, error_code = ?, error_message = ?,
                        available_at = clock_timestamp() + (? * interval '1 second'),
                        completed_at = CASE WHEN ? THEN NULL ELSE clock_timestamp() END, lease_until = NULL, lease_token = NULL
                    WHERE id = ? AND lease_token = ? AND status = 'RUNNING' AND lease_until > clock_timestamp()
                    """, retry ? "RETRY_WAIT" : "FAILED", code, message, claim.attempt() * 10, retry, claim.id(), claim.token());
            if (changed == 1 && retry) outbox.enqueue(claim.id());
        });
    }

    @Scheduled(fixedDelayString = "${paperly.worker.cleanup-ms:60000}")
    public void cleanUnpublishedOutputs() {
        var keys = jdbc.queryForList("""
                WITH due AS (
                    SELECT u.object_key FROM document_output_upload u
                    WHERE u.cleanup_after <= statement_timestamp()
                      AND NOT EXISTS (
                        SELECT 1 FROM document_job j WHERE j.id = u.job_id AND j.status = 'RUNNING'
                          AND j.lease_token = u.lease_token AND j.lease_until > clock_timestamp()
                      )
                    ORDER BY u.cleanup_after LIMIT 32 FOR UPDATE OF u SKIP LOCKED
                )
                UPDATE document_output_upload u SET discarding = true, cleanup_after = clock_timestamp() + interval '5 minutes'
                FROM due WHERE u.object_key = due.object_key RETURNING u.object_key
                """, UUID.class);
        for (UUID key : keys) {
            try {
                files.removeUnpublished(key);
                jdbc.update("DELETE FROM document_output_upload WHERE object_key = ?", key);
            } catch (Exception error) {
                log.warn("Could not remove staged document output key={}", key, error);
            }
        }
    }

    private void removeWorkspace(Path work) {
        try (var paths = Files.walk(work)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        } catch (IOException error) {
            log.warn("Cannot clean document workspace", error);
        }
    }

    private static long millisSince(long start, long end) {
        return TimeUnit.NANOSECONDS.toMillis(end - start);
    }
}
