package cn.paperly.report;

import cn.paperly.common.ApiError;
import cn.paperly.defense.DefenseLifecycle;
import cn.paperly.common.ApiException;
import cn.paperly.identity.CurrentStudent;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import static cn.paperly.report.ReportDtos.*;

@Service
public class ReportService {
    private final JdbcTemplate jdbc;
    private final DefenseLifecycle defense;
    private final CurrentStudent currentStudent;
    private final cn.paperly.files.ReportFiles files;

    public ReportService(JdbcTemplate jdbc, CurrentStudent currentStudent, cn.paperly.files.ReportFiles files, DefenseLifecycle defense) {
        this.files = files;
        this.defense = defense;
        this.jdbc = jdbc;
        this.currentStudent = currentStudent;
    }

    private void student() {
        boolean available = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM app_user u JOIN student_profile p ON p.user_id = u.id
                WHERE u.id = ? AND u.enabled = true AND u.role = 'STUDENT')
                """, Boolean.class, currentStudent.id()));
        if (!available) throw new ApiException(HttpStatus.FORBIDDEN, "STUDENT_UNAVAILABLE", "当前学生账号不可用");
    }

    @Transactional
    public Draft create() {
        student();
        jdbc.update("INSERT INTO student_report(id, student_id) VALUES (?, ?) ON CONFLICT (student_id) DO NOTHING",
                UUID.randomUUID(), currentStudent.id());
        UUID reportId = jdbc.queryForObject("SELECT id FROM student_report WHERE student_id = ?", UUID.class, currentStudent.id());
        jdbc.update("INSERT INTO report_draft(id, report_id) VALUES (?, ?) ON CONFLICT (report_id) DO NOTHING",
                UUID.randomUUID(), reportId);
        jdbc.queryForObject("SELECT id FROM report_draft WHERE report_id = ? FOR UPDATE", UUID.class, reportId);
        return load();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Draft get() {
        student();
        return load();
    }

    @Transactional
    public Draft saveBasicInfo(BasicInfoRequest request) {
        student();
        lock(request.expectedRevision());
        int updated = jdbc.update("""
                UPDATE report_draft d SET topic = ?, report_date = ?, revision = revision + 1, updated_at = CURRENT_TIMESTAMP
                FROM student_report r WHERE d.report_id = r.id AND r.student_id = ? AND d.revision = ?
                """, request.topic().strip(), request.reportDate(), currentStudent.id(), request.expectedRevision());
        requireUpdated(updated);
        return load();
    }

    @Transactional
    public Draft savePlans(PlanRequest request) {
        student();
        lock(request.expectedRevision());
        var errors = new ArrayList<ApiError.Detail>();
        for (int i = 0; i < request.plans().size(); i++) {
            Plan p = request.plans().get(i);
            if (p.startDate().isAfter(p.endDate())) {
                errors.add(new ApiError.Detail("plans[" + i + "].endDate", "结束日期不能早于开始日期"));
            }
        }
        if (!errors.isEmpty()) throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                "VALIDATION_FAILED", "请检查计划日期", errors);
        int updated = jdbc.update("""
                UPDATE report_draft d SET revision = revision + 1, updated_at = CURRENT_TIMESTAMP
                FROM student_report r WHERE d.report_id = r.id AND r.student_id = ? AND d.revision = ?
                """, currentStudent.id(), request.expectedRevision());
        requireUpdated(updated);
        UUID id = draftId();
        jdbc.update("DELETE FROM report_draft_plan WHERE draft_id = ?", id);
        for (int i = 0; i < request.plans().size(); i++) {
            Plan p = request.plans().get(i);
            jdbc.update("""
                    INSERT INTO report_draft_plan(id, draft_id, position, start_date, end_date, work, outcome)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, UUID.randomUUID(), id, i, p.startDate(), p.endDate(), p.work().strip(), p.outcome().strip());
        }
        return load();
    }

    private void requireUpdated(int count) {
        if (count == 1) return;
        draftId();
        throw new ApiException(HttpStatus.CONFLICT, "DRAFT_REVISION_CONFLICT", "草稿已被其他页面修改，请读取最新草稿后再保存");
    }

    public UUID lock(long expectedRevision) {
        UUID id = draftId();
        UUID studentId = currentStudent.id();
        jdbc.queryForObject("SELECT id FROM student_report WHERE student_id = ? FOR UPDATE", UUID.class, studentId);
        defense.requireReportEditable(studentId);
        Long revision = jdbc.queryForObject("SELECT revision FROM report_draft WHERE id = ? FOR UPDATE", Long.class, id);
        if (revision != expectedRevision) throw new ApiException(HttpStatus.CONFLICT, "DRAFT_REVISION_CONFLICT", "草稿已被修改，请读取最新草稿后再保存");
        if (pending(id)) throw new ApiException(HttpStatus.CONFLICT, "REPORT_PENDING_REVIEW", "报告正在等待指导审核，请先撤回后再修改");
        return id;
    }
    public boolean editable(UUID id) {
        return !defense.reportFrozen(currentStudent.id()) && !pending(id);
    }

    private boolean pending(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM report_version v JOIN report_draft d ON d.report_id = v.report_id WHERE d.id = ? AND v.lifecycle = 'OPEN')", Boolean.class, id));
    }
    public void bump(UUID id) { jdbc.update("UPDATE report_draft SET revision = revision + 1, updated_at = clock_timestamp() WHERE id = ?", id); }

    private UUID draftId() {
        List<UUID> ids = jdbc.query("""
                SELECT d.id FROM report_draft d JOIN student_report r ON d.report_id = r.id WHERE r.student_id = ?
                """, (rs, n) -> rs.getObject(1, UUID.class), currentStudent.id());
        if (ids.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "DRAFT_NOT_FOUND", "尚未创建报告草稿");
        return ids.get(0);
    }

    private Draft load() {
        UUID id = draftId();
        var plans = jdbc.query("SELECT start_date, end_date, work, outcome FROM report_draft_plan WHERE draft_id = ? ORDER BY position",
                (rs, n) -> new Plan(rs.getObject(1, java.time.LocalDate.class), rs.getObject(2, java.time.LocalDate.class),
                        rs.getString(3), rs.getString(4)), id);
        var courses = jdbc.query("SELECT name, credits, grade FROM report_draft_course WHERE draft_id = ? ORDER BY position",
                (rs, n) -> new cn.paperly.documents.ReportData.Course(rs.getString(1), rs.getBigDecimal(2), rs.getString(3)), id);
        var sections = new java.util.LinkedHashMap<String, cn.paperly.files.ReportFiles.FileInfo>();
        jdbc.query("SELECT section, file_id FROM report_draft_section WHERE draft_id = ? ORDER BY section", rs -> {
            sections.put(rs.getString(1), files.info(rs.getObject(2, UUID.class)));
        }, id);
        return jdbc.queryForObject("SELECT id, revision, topic, report_date, updated_at FROM report_draft WHERE id = ?",
                (rs, n) -> new Draft(id, rs.getLong("revision"), rs.getString("topic"),
                        rs.getObject("report_date", java.time.LocalDate.class), plans, rs.getTimestamp("updated_at").toInstant(), courses, sections, editable(id)), id);
    }
}
