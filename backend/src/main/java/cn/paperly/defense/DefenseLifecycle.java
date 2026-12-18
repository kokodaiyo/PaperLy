package cn.paperly.defense;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import static cn.paperly.defense.DefenseQueries.at;
import static cn.paperly.defense.DefenseQueries.conflict;
import static cn.paperly.defense.DefenseQueries.id;

@Component
public class DefenseLifecycle {
    private final JdbcTemplate jdbc;
    private final Clock clock;

    private final DefenseQueries queries;
    private final DefenseReviews reviews;

    DefenseLifecycle(JdbcTemplate jdbc, Clock clock, DefenseQueries queries, DefenseReviews reviews) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.queries = queries;
        this.reviews = reviews;
    }

    public record ReportContext(UUID roundId, UUID publicationId, String taskType) {}

    public boolean reportFrozen(UUID studentId) {
        String status = queries.status(studentId);
        if (switch (status) {
            case "IN_PROGRESS", "AWAITING_RESULT", "CORRECTING", "COMPLETED" -> true;
            default -> false;
        }) return true;
        return "BOOKED".equals(status) && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM defense_session_assignment a JOIN defense_session s ON s.id = a.session_id
                    WHERE a.student_id = ? AND a.state = 'ACTIVE' AND s.starts_at <= ?
                )
                """, Boolean.class, studentId, at(clock.instant())));
    }

    public void requireReportEditable(UUID studentId) {
        if (reportFrozen(studentId)) {
            throw conflict("DEFENSE_REPORT_FROZEN", "当前答辩进度暂不允许修改或提交报告");
        }
    }

    /** Must run while the caller holds the student_report lock. */
    public ReportContext reportSubmission(UUID studentId) {
        requireReportEditable(studentId);
        return jdbc.query("""
                SELECT r.id AS round_id, p.id AS publication_id, p.outcome
                FROM defense_round r JOIN defense_result_publication p ON p.id = r.current_publication_id
                WHERE r.student_id = ? ORDER BY r.number DESC LIMIT 1
                """, (rs, row) -> new ReportContext(id(rs, "round_id"), id(rs, "publication_id"),
                "PASS_WITH_REVISION".equals(rs.getString("outcome")) ? "POST_DEFENSE" : "PRE_DEFENSE"), studentId)
                .stream().findFirst().orElse(new ReportContext(null, null, "PRE_DEFENSE"));
    }

    void advance(UUID sessionId) {
        record Timing(String state, Instant start, Instant end) {}
        var session = jdbc.query("""
                SELECT state, starts_at, ends_at FROM defense_session WHERE id = ? FOR UPDATE
                """, (rs, row) -> new Timing(rs.getString("state"), DefenseQueries.time(rs, "starts_at"),
                DefenseQueries.time(rs, "ends_at")), sessionId).get(0);
        Instant now = clock.instant();
        if ("SCHEDULED".equals(session.state()) && !session.start().isAfter(now)) {
            if (!hasAvailableRoster(sessionId)) {
                // Retry on a later poll after the administrator restores the relevant accounts.
                return;
            }
            start(sessionId, session.start());
        } else if (!"STARTED".equals(session.state())) {
            return;
        }
        if (!session.end().isAfter(now)) {
            var rounds = jdbc.queryForList("""
                    UPDATE defense_round SET state = 'AWAITING_RESULT'
                    WHERE session_id = ? AND state = 'IN_PROGRESS' RETURNING id
                    """, UUID.class, sessionId);
            rounds.forEach(reviews::notifyReady);
            jdbc.update("UPDATE defense_session SET state = 'ENDED' WHERE id = ?", sessionId);
        }
    }

    private boolean hasAvailableRoster(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT count(*) FILTER (WHERE t.leader) = 1 AND bool_and(u.enabled AND u.role = 'TEACHER')
                FROM defense_session_teacher t JOIN app_user u ON u.id = t.teacher_id WHERE t.session_id = ?
                """, Boolean.class, id));
    }

    private void start(UUID sessionId, Instant beginning) {
        jdbc.queryForList("""
                SELECT p.id FROM student_report p JOIN defense_session_assignment a ON a.student_id = p.student_id
                WHERE a.session_id = ? AND a.state = 'ACTIVE' ORDER BY p.id FOR UPDATE OF p
                """, UUID.class, sessionId);
        int enrolled = jdbc.queryForObject("""
                SELECT count(*) FROM defense_session_assignment WHERE session_id = ? AND state = 'ACTIVE'
                """, Integer.class, sessionId);
        int created = jdbc.update("""
                INSERT INTO defense_round(id, assignment_id, student_id, session_id, number, locked_report_version_id,
                                          state, locked_group_name)
                SELECT a.id, a.id, a.student_id, a.session_id, a.expected_round, approved.id, 'IN_PROGRESS', g.name
                FROM defense_session_assignment a JOIN student_report p ON p.student_id = a.student_id
                JOIN defense_session s ON s.id = a.session_id JOIN defense_group g ON g.id = s.group_id
                JOIN LATERAL (
                    SELECT v.id FROM report_version v JOIN report_review w ON w.version_id = v.id
                    WHERE v.report_id = p.id AND v.lifecycle = 'REVIEWED' AND w.review_type = 'PRE_DEFENSE'
                      AND w.decision = 'APPROVED' AND w.reviewed_at <= ?
                      AND v.source_publication_id IS NOT DISTINCT FROM (
                          SELECT previous.current_publication_id FROM defense_round previous
                          WHERE previous.student_id = a.student_id AND previous.number = a.expected_round - 1
                            AND previous.state <> 'CANCELLED')
                    ORDER BY v.number DESC LIMIT 1
                ) approved ON true
                WHERE a.session_id = ? AND a.state = 'ACTIVE'
                """, at(beginning), sessionId);
        if (created != enrolled) throw new IllegalStateException("A scheduled defense is missing an approved report");
        jdbc.update("""
                INSERT INTO defense_round_teacher(round_id, teacher_id, leader)
                SELECT r.id, t.teacher_id, t.leader FROM defense_round r JOIN defense_session_teacher t
                  ON t.session_id = r.session_id WHERE r.session_id = ?
                """, sessionId);
        jdbc.update("UPDATE defense_session_assignment SET state = 'USED' WHERE session_id = ? AND state = 'ACTIVE'", sessionId);
        jdbc.update("UPDATE defense_session SET state = 'STARTED' WHERE id = ?", sessionId);
    }
}

@Component
@ConditionalOnWebApplication
class DefenseLifecyclePoller {
    private static final Logger log = LoggerFactory.getLogger(DefenseLifecyclePoller.class);

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final DefenseLifecycle lifecycle;
    private final TransactionTemplate transactions;

    DefenseLifecyclePoller(JdbcTemplate jdbc, Clock clock, DefenseLifecycle lifecycle, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.lifecycle = lifecycle;
        this.transactions = new TransactionTemplate(manager);
    }

    @Scheduled(fixedDelayString = "${paperly.defense.poll-ms:2000}")
    void advanceDueSessions() {
        var now = at(clock.instant());
        var due = jdbc.queryForList("""
                SELECT id FROM defense_session s WHERE (state = 'STARTED' AND ends_at <= ?)
                   OR (state = 'SCHEDULED' AND starts_at <= ? AND NOT EXISTS (
                       SELECT 1 FROM defense_session_teacher t JOIN app_user u ON u.id = t.teacher_id
                       WHERE t.session_id = s.id AND NOT u.enabled))
                ORDER BY starts_at, id LIMIT 50
                """, UUID.class, now, now);
        for (UUID id : due) {
            try { transactions.executeWithoutResult(status -> lifecycle.advance(id)); }
            catch (RuntimeException e) { log.error("Could not advance defense session {}", id, e); }
        }
    }
}
