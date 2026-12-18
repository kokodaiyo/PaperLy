package cn.paperly.report;

import cn.paperly.defense.DefenseLifecycle;
import cn.paperly.defense.DefenseQueries;

import cn.paperly.common.*;
import cn.paperly.documents.*;
import cn.paperly.files.ReportFiles;
import cn.paperly.identity.*;
import cn.paperly.jobs.DocumentJobs;
import cn.paperly.notification.NotificationOutbox;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import static cn.paperly.report.ReportDtos.*;
import static cn.paperly.report.ReportVersions.*;

@Service
public class ReportPreparation {
    public record CoursePreview(UUID previewId, String fileName, int totalRows, int errorRows, boolean canConfirm, Instant expiresAt, List<CourseExcel.Row> rows) {}
    public record Overview(String status, long revision, Map<String, Boolean> completion, List<String> missing,
                           Version latestVersion, Version effectiveVersion, Version latestReviewedVersion, DocumentJobs.Job latestJob,
                           String progress, boolean editable) {}
    private final JdbcTemplate jdbc;
    private final ReportService drafts;
    private final CurrentStudent student;
    private final ReportFiles files;
    private final TemplateService templates;
    private final CourseExcel excel;
    private final ObjectMapper mapper;
    private final DocumentJobs jobs;
    private final ReportVersions versions;
    private final NotificationOutbox notifications;
    private final DefenseLifecycle defense;
    private final DefenseQueries defenseQueries;
    private final TransactionTemplate transactions;
    private final Semaphore wordValidationSlots;
    private final int wordValidationWaitSeconds;
    public ReportPreparation(JdbcTemplate jdbc, ReportService drafts, CurrentStudent student, ReportFiles files,
                             TemplateService templates, CourseExcel excel, ObjectMapper mapper, DocumentJobs jobs,
                             ReportVersions versions, NotificationOutbox notifications, DefenseLifecycle defense,
                             DefenseQueries defenseQueries, PlatformTransactionManager transactionManager,
                             @Value("${paperly.report.word-validation-concurrency}") int wordValidationConcurrency,
                             @Value("${paperly.report.word-validation-wait-seconds}") int wordValidationWaitSeconds) {
        if (wordValidationConcurrency < 1 || wordValidationWaitSeconds < 1) {
            throw new IllegalArgumentException("Word validation concurrency and wait time must be positive");
        }
        this.jdbc = jdbc; this.drafts = drafts; this.student = student; this.files = files; this.templates = templates; this.excel = excel; this.mapper = mapper; this.jobs = jobs;
        this.versions = versions; this.notifications = notifications; this.defense = defense; this.defenseQueries = defenseQueries;
        this.transactions = new TransactionTemplate(transactionManager);
        this.wordValidationSlots = new Semaphore(wordValidationConcurrency, true);
        this.wordValidationWaitSeconds = wordValidationWaitSeconds;
    }
    @Transactional public CoursePreview preview(MultipartFile upload) throws Exception {
        Draft draft = drafts.get();
        Path tmp = Uploads.copy(upload, ".xlsx", 10L * 1024 * 1024);
        try {
            var rows = excel.read(tmp); int errors = (int) rows.stream().filter(r -> !r.errors().isEmpty()).count();
            String name = ReportFiles.cleanName(upload.getOriginalFilename());
            if (errors > 0) return new CoursePreview(null, name, rows.size(), errors, false, null, rows);
            var saved = files.save(tmp, student.id(), "EXCEL", name); UUID id = UUID.randomUUID();
            Instant expiry = jdbc.queryForObject("SELECT clock_timestamp() + interval '30 minutes'", (rs, n) -> rs.getTimestamp(1).toInstant());
            jdbc.update("INSERT INTO course_import_preview(id,draft_id,owner_id,file_id,rows_json,expires_at) VALUES (?,?,?,?,?::jsonb,?)",
                    id, draft.id(), student.id(), saved.id(), write(rows), Timestamp.from(expiry));
            return new CoursePreview(id, name, rows.size(), 0, true, expiry, rows);
        } finally { Files.deleteIfExists(tmp); }
    }
    @Transactional public Draft confirm(ConfirmCourses request) {
        var preview = jdbc.query("SELECT draft_id, rows_json::text, expires_at <= clock_timestamp() AS expired, confirmed_revision FROM course_import_preview WHERE id = ? AND owner_id = ? FOR UPDATE",
                (rs,n) -> new Object[]{rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3), rs.getObject(4)}, request.previewId(), student.id());
        if (preview.isEmpty()) throw error(HttpStatus.NOT_FOUND, "IMPORT_PREVIEW_NOT_FOUND", "课程预览不存在或无权访问，请重新上传");
        Object[] saved = preview.get(0);
        if (saved[3] != null) return drafts.get(); // Retrying a receipt never reapplies old courses over newer work.
        if ((boolean)saved[2]) throw error(HttpStatus.CONFLICT, "IMPORT_PREVIEW_EXPIRED", "课程预览已过期，请重新上传");
        UUID id = drafts.lock(request.expectedRevision());
        if (!id.equals(saved[0])) throw error(HttpStatus.CONFLICT, "IMPORT_CONFLICT", "课程预览不属于当前草稿");
        List<CourseExcel.Row> rows = read((String)saved[1], new TypeReference<>() {});
        jdbc.update("DELETE FROM report_draft_course WHERE draft_id = ?", id);
        for (int i = 0; i < rows.size(); i++) {
            var r = rows.get(i);
            jdbc.update("INSERT INTO report_draft_course(draft_id,position,name,credits,grade) VALUES (?,?,?,?,?)", id, i, r.name(), r.credits(), r.grade());
        }
        drafts.bump(id);
        jdbc.update("UPDATE course_import_preview SET confirmed_revision = ? WHERE id = ?", request.expectedRevision() + 1, request.previewId());
        event(id, null, "COURSES_IMPORTED");
        return drafts.get();
    }
    public Draft section(String section, long revision, MultipartFile upload) throws Exception {
        int index = ReportData.SECTION_KEYS.indexOf(section);
        if (index < 0) throw error(HttpStatus.BAD_REQUEST, "INVALID_SECTION", "报告部分必须为五个约定栏目之一");
        UUID owner = student.id();
        Path tmp = Uploads.word(upload);
        try {
            UUID templateId = validateWordSection(tmp, index + 1);
            return transactions.execute(status -> {
                UUID id = drafts.lock(revision);
                if (!templateId.equals(templates.lockCurrentId())) {
                    throw error(HttpStatus.CONFLICT, "REPORT_TEMPLATE_CHANGED", "学校模板刚刚更新，请重新上传以按新模板校验");
                }
                var file = files.save(tmp, owner, "SECTION", upload.getOriginalFilename());
                jdbc.update("""
                        INSERT INTO report_draft_section(draft_id, section, file_id) VALUES (?, ?, ?)
                        ON CONFLICT(draft_id, section) DO UPDATE SET file_id = excluded.file_id
                        """, id, section, file.id());
                drafts.bump(id);
                event(id, null, "SECTION_UPLOADED");
                return drafts.get();
            });
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private UUID validateWordSection(Path section, int index) throws java.io.IOException {
        boolean admitted;
        try {
            admitted = wordValidationSlots.tryAcquire(wordValidationWaitSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            admitted = false;
        }
        if (!admitted) {
            throw error(HttpStatus.SERVICE_UNAVAILABLE, "WORD_VALIDATION_BUSY", "Word 校验繁忙，请稍后重新上传");
        }
        try {
            UUID templateId = templates.id();
            Path template = Files.createTempFile("paperly-template-", ".docx");
            try {
                Files.delete(template);
                files.copyVerified(templateId, template);
                DocumentInputs.validateSection(template, section, index);
                return templateId;
            } finally {
                Files.deleteIfExists(template);
            }
        } finally {
            wordValidationSlots.release();
        }
    }
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Overview overview() {
        var ids = jdbc.query("SELECT d.id FROM report_draft d JOIN student_report r ON r.id = d.report_id WHERE r.student_id = ?", (rs,n) -> rs.getObject(1, UUID.class), student.id());
        if (ids.isEmpty()) return new Overview("NOT_STARTED", 0, Map.of(), List.of("请创建报告草稿"), null, null, null, null, progress("NOT_STARTED"), false);
        Draft draft = drafts.get(); var completion = new LinkedHashMap<String, Boolean>();
        var missing = new ArrayList<String>();
        var snapshot = jobs.snapshot(draft);
        var b = snapshot.data().basicInfo();
        boolean basic = java.util.stream.Stream.of(b.name(), b.studentNumber(), b.college(), b.major(), b.className(), b.topic(), b.supervisor()).allMatch(v -> v != null && !v.isBlank()) && draft.reportDate() != null;
        completion.put("basicInfo", basic); if (!basic) missing.add("基本信息、指导老师或报告日期未完整填写");
        completion.put("courses", !draft.courses().isEmpty()); if (draft.courses().isEmpty()) missing.add("请确认导入课程");
        var labels = List.of("立题依据", "内容目标", "方案设计", "课题特色", "基础条件");
        for (int i = 0; i < 5; i++) { String key = ReportData.SECTION_KEYS.get(i); boolean ok = draft.sections().containsKey(key); completion.put(key, ok); if (!ok) missing.add("请上传" + labels.get(i) + " Word"); }
        completion.put("plans", !draft.plans().isEmpty()); if (draft.plans().isEmpty()) missing.add("请至少填写一项计划");
        UUID studentId = student.id();
        Version latest = first(versions.query("WHERE r.student_id = ? ORDER BY v.number DESC LIMIT 1", studentId));
        Version effective = first(versions.query("WHERE r.student_id = ? AND v.id = r.current_defense_version_id", studentId));
        Version reviewed = first(versions.query("WHERE r.student_id = ? AND v.reviewed_at IS NOT NULL ORDER BY v.number DESC LIMIT 1", studentId));
        Version current = first(versions.query("WHERE r.student_id = ? AND v.id = r.latest_nonwithdrawn_version_id", studentId));
        String status = current == null ? "DRAFT" : current.status();
        return new Overview(status, draft.revision(), completion, missing, latest, effective, reviewed,
                jobs.latest(draft.id()), progress(status, defenseQueries.status(studentId)), draft.editable());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<Version> versions(int page, int size) {
        validatePage(page, size);
        UUID studentId = student.id();
        long total = jdbc.queryForObject("""
                SELECT count(*) FROM report_version v JOIN student_report r ON r.id = v.report_id WHERE r.student_id = ?
                """, Long.class, studentId);
        return new Page<>(versions.query("WHERE r.student_id = ? ORDER BY v.number DESC LIMIT ? OFFSET ?",
                studentId, size, (long) page * size), total, page, size);
    }

    public Version version(UUID id) {
        Version version = first(versions.query("WHERE r.student_id = ? AND v.id = ?", student.id(), id));
        if (version == null) throw error(HttpStatus.NOT_FOUND, "VERSION_NOT_FOUND", "报告版本不存在或无权访问");
        return version;
    }

    @Transactional
    public Version submit(SubmitRequest request) {
        UUID studentId = student.id();
        UUID reportId = lockReport(studentId);
        // Serialize submissions, edits and document generation on the existing draft lock.
        jdbc.queryForObject("SELECT id FROM report_draft WHERE report_id = ? FOR UPDATE", UUID.class, reportId);
        Version receipt = first(versions.query("WHERE r.id = ? AND v.job_id = ? AND v.lifecycle <> 'WITHDRAWN'",
                reportId, request.jobId()));
        if (receipt != null) return receipt;
        var context = defense.reportSubmission(studentId);
        drafts.lock(request.expectedRevision());
        var advisor = jdbc.queryForObject("""
                SELECT advisor_id FROM student_profile WHERE user_id = ? FOR UPDATE
                """, UUID.class, studentId);
        if (advisor == null || !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT enabled FROM app_user WHERE id = ? AND role = 'TEACHER'
                """, Boolean.class, advisor))) {
            throw error(HttpStatus.CONFLICT, "ADVISOR_UNAVAILABLE", "请联系管理员分配可用的指导老师后再提交");
        }
        var job = jobs.get(request.jobId());
        if (!job.status().equals("SUCCEEDED") || job.wordFileId() == null || job.pdfFileId() == null) {
            throw error(HttpStatus.CONFLICT, "DOCUMENT_NOT_READY", "Word 和 PDF 均生成成功后才能提交");
        }
        if (job.stale() || job.revision() != request.expectedRevision()) {
            throw error(HttpStatus.CONFLICT, "DOCUMENT_STALE", "报告内容、身份资料或模板已变化，请重新生成后提交");
        }
        files.requireAvailable(job.wordFileId());
        files.requireAvailable(job.pdfFileId());
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO report_version(id, report_id, number, job_id, snapshot, word_file_id, pdf_file_id,
                                           source_version_id, submitted_advisor_id, source_defense_round_id,
                                           source_publication_id, task_type, course_file_id)
                SELECT ?, ?, coalesce(previous.number, 0) + 1, j.id, j.input_json, j.word_file_id, j.pdf_file_id,
                       previous.id, ?, ?, ?, ?, (
                           SELECT p.file_id FROM course_import_preview p
                           WHERE p.draft_id = j.draft_id AND p.confirmed_revision <= j.revision
                           ORDER BY p.confirmed_revision DESC LIMIT 1
                       )
                FROM document_job j LEFT JOIN LATERAL (
                    SELECT id, number FROM report_version WHERE report_id = ? ORDER BY number DESC LIMIT 1
                ) previous ON true WHERE j.id = ?
                """, id, reportId, advisor, context.roundId(), context.publicationId(), context.taskType(), reportId, request.jobId());
        jdbc.update("UPDATE student_report SET latest_nonwithdrawn_version_id = ? WHERE id = ?", id, reportId);
        versions.event(studentId, reportId, id, "REPORT_SUBMITTED");
        notifications.reportPending(studentId);
        return version(id);
    }

    @Transactional
    public Version withdraw(UUID id) {
        // Scope authorization precedes the transition, including when the student has no report.
        version(id);
        UUID studentId = student.id();
        UUID reportId = lockReport(studentId);
        if ("CORRECTING".equals(defenseQueries.status(studentId))) {
            throw error(HttpStatus.CONFLICT, "DEFENSE_REPORT_FROZEN", "答辩结果更正期间暂不能撤回报告");
        }
        if (jdbc.update("""
                UPDATE report_version SET lifecycle = 'WITHDRAWN', withdrawn_at = clock_timestamp()
                WHERE id = ? AND report_id = ? AND lifecycle = 'OPEN'
                """, id, reportId) != 1) throw stateChanged();
        jdbc.update("""
                UPDATE student_report SET latest_nonwithdrawn_version_id = (
                    SELECT id FROM report_version WHERE report_id = ? AND lifecycle <> 'WITHDRAWN'
                    ORDER BY number DESC LIMIT 1
                ) WHERE id = ?
                """, reportId, reportId);
        versions.event(studentId, reportId, id, "REPORT_WITHDRAWN");
        return version(id);
    }

    private UUID lockReport(UUID studentId) {
        return jdbc.query("SELECT id FROM student_report WHERE student_id = ? FOR UPDATE",
                (rs, row) -> rs.getObject(1, UUID.class), studentId).stream().findFirst()
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "DRAFT_NOT_FOUND", "尚未创建报告草稿"));
    }

    private void event(UUID draftId, UUID version, String action) {
        UUID reportId = jdbc.queryForObject("SELECT report_id FROM report_draft WHERE id = ?", UUID.class, draftId);
        versions.event(student.id(), reportId, version, action);
    }
    private String write(Object value) { try { return mapper.writeValueAsString(value); } catch (Exception e) { throw new IllegalStateException(e); } }
    private <T> T read(String json, TypeReference<T> type) { try { return mapper.readValue(json,type); } catch(Exception e) { throw new IllegalStateException(e); } }
    private ApiException error(HttpStatus status, String code, String message) { return new ApiException(status,code,message); }
}
