package cn.paperly.report;

import cn.paperly.common.ApiError;
import cn.paperly.common.ApiException;
import cn.paperly.defense.DefenseDtos.PublishedResult;
import cn.paperly.defense.DefenseDtos.Round;
import cn.paperly.defense.DefenseQueries;
import cn.paperly.identity.CurrentUser;
import cn.paperly.notification.NotificationOutbox;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static cn.paperly.report.ReportVersions.*;
import static cn.paperly.report.AdvisorTasks.FROM;
import cn.paperly.report.AdvisorTasks.Task;

@RestController
@RequestMapping("/api/v1/advisor/tasks")
public class AdvisorReviews {
    public record Detail(UUID id, String reviewType, UUID studentId, String studentName, String studentNumber, Version version, PublishedResult defenseResult, boolean canDecide, List<Round> publishedRounds) {}
    public record Decision(String decision, String comment) {}
    private record Target(UUID reportId, UUID studentId, UUID advisorId, int number, String taskType, UUID roundId, UUID publicationId) {}

    private final AdvisorTasks tasks;
    private final JdbcTemplate jdbc;
    private final CurrentUser current;
    private final ReportVersions versions;
    private final NotificationOutbox notifications;
    private final DefenseQueries defense;

    public AdvisorReviews(AdvisorTasks tasks, JdbcTemplate jdbc, CurrentUser current, ReportVersions versions, NotificationOutbox notifications,
                          DefenseQueries defense) {
        this.tasks = tasks;
        this.jdbc = jdbc;
        this.current = current;
        this.versions = versions;
        this.notifications = notifications;
        this.defense = defense;
    }

    @GetMapping
    public Page<Task> list(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
                           @RequestParam(defaultValue = "PENDING") String state, @RequestParam(required = false) UUID studentId) {
        return tasks.list(page, size, state, studentId);
    }

    @GetMapping("/{taskId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail detail(@PathVariable UUID taskId) {
        return detailFor(taskId, current.requireRole("TEACHER").id());
    }

    @PostMapping("/{taskId}/decision")
    @Transactional
    public Detail decide(@PathVariable UUID taskId, @RequestBody Decision request) {
        UUID advisorId = current.requireRole("TEACHER").id();
        // The first check keeps requests from unrelated teachers from locking the report.
        UUID reportId = jdbc.query("""
                SELECT v.report_id
                """ + FROM + " AND v.id = ?", (rs, row) -> rs.getObject(1, UUID.class),
                advisorId, null, null, taskId).stream().findFirst().orElseThrow(AdvisorReviews::notFound);
        jdbc.queryForObject("SELECT id FROM student_report WHERE id = ? FOR UPDATE", UUID.class, reportId);
        // Recheck after acquiring the same relationship lock used by advisor assignment.
        var target = jdbc.query("""
                SELECT r.id, r.student_id, p.advisor_id, v.number, v.task_type, v.source_defense_round_id, v.source_publication_id
                FROM report_version v
                JOIN student_report r ON r.id = v.report_id JOIN student_profile p ON p.user_id = r.student_id
                WHERE v.id = ? FOR UPDATE OF p
                """, (rs, row) -> new Target(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getInt(4), rs.getString(5),
                rs.getObject(6, UUID.class), rs.getObject(7, UUID.class)), taskId).stream().findFirst().orElseThrow(AdvisorReviews::notFound);
        if (!advisorId.equals(target.advisorId())) throw notFound();
        String defenseStatus = defense.status(target.studentId());
        if ("CORRECTING".equals(defenseStatus)) {
            throw new ApiException(HttpStatus.CONFLICT, "DEFENSE_REPORT_FROZEN", "答辩结果更正期间暂不能验收报告");
        }
        if (target.roundId() != null) {
            var publication = defense.currentPublication(target.roundId());
            if (publication == null || !publication.id().equals(target.publicationId())) throw stateChanged();
        }

        String decision = request.decision();
        String comment = request.comment() == null ? "" : request.comment().strip();
        if (!"APPROVED".equals(decision) && !"CHANGES_REQUESTED".equals(decision)) {
            throw invalid("decision", "请选择通过或待修改");
        }
        if (comment.isBlank() || comment.codePointCount(0, comment.length()) > 1000) {
            throw invalid("comment", "请填写 1 到 1000 字的指导意见");
        }
        if (jdbc.update("UPDATE report_version SET lifecycle = 'REVIEWED' WHERE id = ? AND lifecycle = 'OPEN'", taskId) != 1) {
            throw stateChanged();
        }
        jdbc.update("""
                INSERT INTO report_review(version_id, review_type, decision, reviewer_id, comment, reviewed_at)
                VALUES (?, ?, ?, ?, ?, clock_timestamp())
                """, taskId, target.taskType(), decision, advisorId, comment);
        if ("APPROVED".equals(decision) && "PRE_DEFENSE".equals(target.taskType())) {
            jdbc.update("UPDATE student_report SET current_defense_version_id = ? WHERE id = ?", taskId, target.reportId());
        }
        versions.event(advisorId, target.reportId(), taskId, "REPORT_REVIEWED");
        notifications.reportReviewed(taskId, target.studentId(), decision, target.number());
        return detailFor(taskId, advisorId);
    }

    private Detail detailFor(UUID taskId, UUID advisorId) {
        var detail = jdbc.query("""
                SELECT v.*, p.user_id, s.name AS student_name, s.login_name
                """ + FROM + " AND v.id = ?", (rs, row) -> new Detail(taskId, rs.getString("review_type"),
                rs.getObject("user_id", UUID.class), rs.getString("student_name"), rs.getString("login_name"),
                versions.map(rs, row), null, "PENDING_REVIEW".equals(rs.getString("status")), List.of()),
                advisorId, null, null, taskId).stream().findFirst().orElseThrow(AdvisorReviews::notFound);
        var roundId = detail.version().sourceDefenseRoundId();
        var result = roundId == null ? null : defense.currentPublication(roundId);
        var published = defense.rounds(detail.studentId()).stream().filter(round -> round.result() != null).toList();
        return new Detail(detail.id(), detail.reviewType(), detail.studentId(), detail.studentName(), detail.studentNumber(),
                detail.version(), result, detail.canDecide() && !"CORRECTING".equals(defense.status(detail.studentId())), published);
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "TASK_NOT_FOUND", "审核任务不存在或当前无权访问");
    }

    private static ApiException invalid(String field, String message) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "请检查审核结论及评语",
                List.of(new ApiError.Detail(field, message)));
    }
}
