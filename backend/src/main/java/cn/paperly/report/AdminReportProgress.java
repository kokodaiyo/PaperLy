package cn.paperly.report;

import cn.paperly.common.ApiException;
import cn.paperly.defense.DefenseDtos.StudentProgress;
import cn.paperly.defense.DefenseDtos.RoundAudit;
import cn.paperly.defense.DefenseQueries;
import cn.paperly.identity.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

import static cn.paperly.report.ReportVersions.*;

@RestController
@RequestMapping("/api/v1/admin/students/{studentId}/progress")
public class AdminReportProgress {
    private record Student(String name, String studentNumber, String advisorName, UUID reportId,
                           UUID latestVersionId, UUID effectiveVersionId) {}
    public record Progress(UUID studentId, String studentName, String studentNumber, String advisorName,
                           String status, String progress, UUID latestVersionId, UUID effectiveVersionId,
                           Page<Version> versions, StudentProgress defense, List<RoundAudit> correctionHistory) {}

    private final JdbcTemplate jdbc;
    private final CurrentUser current;
    private final ReportVersions versions;
    private final DefenseQueries defense;

    public AdminReportProgress(JdbcTemplate jdbc, CurrentUser current, ReportVersions versions, DefenseQueries defense) {
        this.jdbc = jdbc;
        this.current = current;
        this.versions = versions;
        this.defense = defense;
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Progress get(@PathVariable UUID studentId, @RequestParam(defaultValue = "0") int page,
                        @RequestParam(defaultValue = "20") int size) {
        current.requireRole("ADMIN");
        validatePage(page, size);
        var student = jdbc.query("""
                SELECT u.name, u.login_name, a.name, r.id, r.latest_nonwithdrawn_version_id, r.current_defense_version_id
                FROM student_profile p JOIN app_user u ON u.id = p.user_id
                LEFT JOIN app_user a ON a.id = p.advisor_id LEFT JOIN student_report r ON r.student_id = p.user_id
                WHERE p.user_id = ?
                """, (rs, row) -> new Student(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getObject(4, UUID.class), rs.getObject(5, UUID.class), rs.getObject(6, UUID.class)), studentId)
                .stream().findFirst().orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "STUDENT_NOT_FOUND", "学生不存在"));
        String status = student.reportId() == null ? "NOT_STARTED" : "DRAFT";
        if (student.latestVersionId() != null) {
            status = jdbc.queryForObject("SELECT status FROM report_version_history WHERE id = ?", String.class, student.latestVersionId());
        }
        long total = jdbc.queryForObject("SELECT count(*) FROM report_version WHERE report_id = ?", Long.class, student.reportId());
        var items = versions.query("WHERE r.id = ? ORDER BY v.number DESC LIMIT ? OFFSET ?", student.reportId(), size, (long) page * size);
        var defenseProgress = defense.progress(studentId);
        return new Progress(studentId, student.name(), student.studentNumber(), student.advisorName(), status, progress(status, defenseProgress.status()),
                student.latestVersionId(), student.effectiveVersionId(), new Page<>(items, total, page, size), defenseProgress, defense.correctionHistory(studentId));
    }
}
