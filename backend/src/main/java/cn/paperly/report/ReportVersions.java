package cn.paperly.report;

import cn.paperly.common.ApiException;
import cn.paperly.jobs.DocumentJobs;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Component
public class ReportVersions {
    public record Version(UUID id, int number, String status, UUID jobId, DocumentJobs.Snapshot snapshot,
                          UUID wordFileId, UUID pdfFileId, String reviewComment, Instant reviewedAt,
                          Instant submittedAt, Instant withdrawnAt, UUID sourceVersionId, String reviewType,
                          UUID reviewerId, String reviewerName, UUID submittedAdvisorId, UUID courseFileId, UUID sourceDefenseRoundId) {}
    public record Page<T>(List<T> items, long total, int page, int size) {}

    private final JdbcTemplate jdbc;
    private final DocumentJobs jobs;

    public ReportVersions(JdbcTemplate jdbc, DocumentJobs jobs) {
        this.jdbc = jdbc;
        this.jobs = jobs;
    }

    List<Version> query(String suffix, Object... parameters) {
        return jdbc.query("""
                SELECT v.* FROM report_version_history v JOIN student_report r ON r.id = v.report_id
                """ + suffix, this::map, parameters);
    }

    Version map(ResultSet rs, int row) throws SQLException {
        return new Version(rs.getObject("id", UUID.class), rs.getInt("number"), rs.getString("status"),
                rs.getObject("job_id", UUID.class), jobs.decode(rs.getString("snapshot")),
                rs.getObject("word_file_id", UUID.class), rs.getObject("pdf_file_id", UUID.class),
                rs.getString("review_comment"), instant(rs, "reviewed_at"), instant(rs, "submitted_at"),
                instant(rs, "withdrawn_at"), rs.getObject("source_version_id", UUID.class),
                rs.getString("review_type"), rs.getObject("reviewer_id", UUID.class), rs.getString("reviewer_name"),
                rs.getObject("submitted_advisor_id", UUID.class), rs.getObject("course_file_id", UUID.class),
                rs.getObject("source_defense_round_id", UUID.class));
    }

    void event(UUID actorId, UUID reportId, UUID versionId, String action) {
        jdbc.update("""
                INSERT INTO report_event(id, actor_id, report_id, version_id, action, trace_id) VALUES (?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), actorId, reportId, versionId, action, MDC.get("traceId"));
    }

    static Version first(List<Version> versions) {
        return versions.isEmpty() ? null : versions.get(0);
    }

    static String progress(String reportStatus, String defenseStatus) {
        return switch (defenseStatus) {
            case "NOT_SUBMITTED", "PENDING_REVIEW", "ELIGIBLE", "CHANGES_REQUESTED" -> progress(reportStatus);
            default -> defenseStatus;
        };
    }

    static String progress(String status) {
        return switch (status) {
            case "PENDING_REVIEW" -> "PENDING_ADVISOR_REVIEW";
            case "APPROVED" -> "ADVISOR_APPROVED_AWAITING_BOOKING";
            case "CHANGES_REQUESTED" -> "ADVISOR_CHANGES_REQUESTED";
            default -> "NOT_SUBMITTED";
        };
    }

    static void validatePage(int page, int size) {
        if (page < 0 || page > 100000 || size < 1 || size > 100) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAGE", "页码或每页数量有误");
        }
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        var value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    static ApiException stateChanged() {
        return new ApiException(HttpStatus.CONFLICT, "VERSION_STATE_CHANGED", "报告版本状态已变化，请刷新后查看");
    }
}
