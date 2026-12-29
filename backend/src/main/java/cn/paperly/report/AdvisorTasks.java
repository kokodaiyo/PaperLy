package cn.paperly.report;

import cn.paperly.common.ApiException;
import cn.paperly.identity.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

import static cn.paperly.report.ReportVersions.*;

@Service
public class AdvisorTasks {
    private final JdbcTemplate jdbc;
    private final CurrentUser current;

    AdvisorTasks(JdbcTemplate jdbc, CurrentUser current) {
        this.jdbc = jdbc;
        this.current = current;
    }

    public record Task(UUID id, String reviewType, UUID studentId, String studentName, String studentNumber,
                       int versionNumber, String topic, String status, Instant submittedAt, Instant reviewedAt) {}
    static final String FROM = """
            FROM report_version_history v JOIN student_report r ON r.id = v.report_id
            JOIN student_profile p ON p.user_id = r.student_id JOIN app_user s ON s.id = p.user_id
            WHERE p.advisor_id = ? AND (?::uuid IS NULL OR p.user_id = ?)
            """;
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<Task> list(int page, int size, String state, UUID studentId) {
        UUID advisorId = current.requireRole("TEACHER").id();
        validatePage(page, size);
        String filter = switch (state) {
            case "PENDING" -> " AND v.lifecycle = 'OPEN'";
            case "PROCESSED" -> " AND v.lifecycle <> 'OPEN'";
            case "ALL" -> "";
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TASK_STATE", "任务状态筛选有误");
        };
        long total = jdbc.queryForObject("SELECT count(*) " + FROM + filter, Long.class, advisorId, studentId, studentId);
        var items = jdbc.query("""
                SELECT v.id, v.review_type, p.user_id, s.name, s.login_name, v.number,
                       v.snapshot #>> '{data,basicInfo,topic}' AS topic, v.status, v.submitted_at, v.reviewed_at
                """ + FROM + filter + " ORDER BY v.submitted_at DESC, v.id DESC LIMIT ? OFFSET ?",
                (rs, row) -> new Task(rs.getObject("id", UUID.class), rs.getString("review_type"),
                        rs.getObject("user_id", UUID.class), rs.getString("name"), rs.getString("login_name"),
                        rs.getInt("number"), rs.getString("topic"), rs.getString("status"),
                        instant(rs, "submitted_at"), instant(rs, "reviewed_at")),
                advisorId, studentId, studentId, size, (long) page * size);
        return new Page<>(items, total, page, size);
    }
}
