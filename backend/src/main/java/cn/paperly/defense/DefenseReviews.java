package cn.paperly.defense;

import cn.paperly.common.ApiException;
import cn.paperly.notification.NotificationOutbox;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

import static cn.paperly.defense.DefenseDtos.*;
import static cn.paperly.defense.DefenseQueries.*;

@Service
class DefenseReviews {
    private record Target(UUID studentId, String state, UUID publicationId, boolean leader, UUID reportVersionId) {}

    private final JdbcTemplate jdbc;
    private final DefenseQueries queries;
    private final NotificationOutbox notifications;

    DefenseReviews(JdbcTemplate jdbc, DefenseQueries queries, NotificationOutbox notifications) {
        this.jdbc = jdbc;
        this.queries = queries;
        this.notifications = notifications;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TeacherRound detail(UUID teacher, UUID round) {
        var target = teacherTarget(teacher, round, false);
        var summary = queries.round(round);
        var visibleRound = target.leader() ? summary : new Round(summary.id(), summary.number(), summary.state(),
                summary.session(), null, summary.cancellationReason());
        var own = ownScore(round, teacher);
        // Only the leader receives the roster's submitted scores. Private drafts stay private.
        var progress = target.leader() ? reviewers(round) : List.<ReviewProgress>of();
        Integer average = target.leader() ? average(progress) : null;
        return jdbc.queryForObject("""
                SELECT u.name, u.login_name, v.id, v.pdf_file_id FROM defense_round r
                JOIN app_user u ON u.id = r.student_id JOIN report_version v ON v.id = r.locked_report_version_id
                WHERE r.id = ?
                """, (rs, row) -> new TeacherRound(visibleRound, target.studentId(), rs.getString(1), rs.getString(2),
                id(rs, "id"), id(rs, "pdf_file_id"), own, target.leader(), progress, average,
                average != null && canPublish(target.state())), round);
    }

    @Transactional
    public Score score(UUID teacher, UUID round, ScoreInput input, boolean submit) {
        var target = teacherTarget(teacher, round, true);
        requireScoring(target.state());
        var before = ownScore(round, teacher);
        if (before != null && ready(before.state())) {
            throw conflict("DEFENSE_SCORE_LOCKED", "评分已提交，组长退回后才能修改");
        }
        String comment = text(input.comment(), submit, "评分意见");
        Integer score = null;
        if (input.score() != null) {
            try { score = input.score().intValueExact(); }
            catch (ArithmeticException e) { throw invalid("请填写 0 到 100 的整数分数"); }
        } else if (submit) {
            throw invalid("请填写 0 到 100 的整数分数");
        }
        jdbc.update("""
                INSERT INTO defense_score(id, round_id, teacher_id, state, score, comment, submitted_at)
                VALUES (?, ?, ?, ?, ?, ?, CASE WHEN ? THEN clock_timestamp() END)
                ON CONFLICT (round_id, teacher_id) DO UPDATE SET
                  state = EXCLUDED.state, score = EXCLUDED.score, comment = EXCLUDED.comment, submitted_at = EXCLUDED.submitted_at
                """, UUID.randomUUID(), round, teacher,
                submit ? "SUBMITTED" : before == null ? "DRAFT" : before.state(),
                score, comment, submit);
        if (submit) notifyReady(round);
        return ownScore(round, teacher);
    }

    @Transactional
    public TeacherRound returnScore(UUID teacher, UUID round, UUID scoreId, ReasonInput input) {
        var target = teacherTarget(teacher, round, true);
        requireLeader(target);
        requireScoring(target.state());
        var owner = jdbc.queryForList("""
                SELECT teacher_id FROM defense_score WHERE id = ? AND round_id = ?
                """, UUID.class, scoreId, round).stream().findFirst()
                .orElseThrow(() -> missing("DEFENSE_SCORE_NOT_FOUND", "本轮评分不存在"));
        var before = ownScore(round, owner);
        if (!"SUBMITTED".equals(before.state())
                && !("CORRECTING".equals(target.state()) && "LOCKED".equals(before.state()))) {
            throw conflict("DEFENSE_SCORE_NOT_SUBMITTED", "只能退回已提交的评分");
        }
        String reason = text(input.reason(), true, "退回原因");
        jdbc.update("UPDATE defense_score SET state = 'RETURNED', return_reason = ? WHERE id = ?", reason, scoreId);
        jdbc.update("UPDATE defense_round SET ready_notice_id = NULL WHERE id = ?", round);
        UUID event = audit(teacher, round, "SCORE_RETURNED", reason, scoreId);
        notifications.defense(event, owner, "DEFENSE_SCORE_RETURNED", "答辩评分待修改", "请查看组长的退回原因并重新提交。", round);
        return detail(teacher, round);
    }

    @Transactional
    public TeacherRound publish(UUID teacher, UUID round, PublishInput input) {
        var first = teacherTarget(teacher, round, false);
        requireLeader(first);
        lockReport(first.studentId());
        var target = teacherTarget(teacher, round, true);
        if (!canPublish(target.state())) {
            throw conflict("DEFENSE_PUBLICATION_UNAVAILABLE", "场次结束并进入待发布或结果更正后才能发布");
        }
        Integer average = average(reviewers(round));
        if (average == null) throw conflict("DEFENSE_SCORES_INCOMPLETE", "需要所有评委提交评分后才能发布");
        if (average < 60 && input.outcome() != Outcome.FAIL) {
            throw invalid("最终成绩低于 60 分，答辩结果必须为不通过");
        }
        String opinion = text(input.groupOpinion(), true, "答辩组综合意见");
        UUID publication = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO defense_result_publication(id, round_id, revision, outcome, final_score,
                                                       group_opinion, group_name, published_by)
                SELECT ?, r.id, 1 + coalesce((SELECT max(p.revision) FROM defense_result_publication p WHERE p.round_id = r.id), 0),
                       ?, ?, ?, r.locked_group_name, ?
                FROM defense_round r
                WHERE r.id = ?
                """, publication, input.outcome().name(), average, opinion, teacher, round);
        jdbc.update("""
                INSERT INTO defense_publication_score(publication_id, round_id, teacher_id, teacher_name, score, comment, leader)
                SELECT ?, t.round_id, t.teacher_id, u.name, s.score, s.comment, t.leader
                FROM defense_round_teacher t JOIN app_user u ON u.id = t.teacher_id
                JOIN defense_score s USING (round_id, teacher_id) WHERE t.round_id = ?
                """, publication, round);
        jdbc.update("UPDATE defense_score SET state = 'LOCKED' WHERE round_id = ?", round);
        jdbc.update("UPDATE defense_round SET state = 'PUBLISHED', current_publication_id = ? WHERE id = ?", publication, round);
        if (latestRound(round)) closeSupersededTask(teacher, target.studentId());
        boolean correction = "CORRECTING".equals(target.state());
        audit(teacher, round, correction ? "RESULT_REPUBLISHED" : "RESULT_PUBLISHED", null, publication);
        notifications.defense(publication, target.studentId(), "DEFENSE_RESULT_PUBLISHED",
                correction ? "更正后的答辩结果已发布" : "答辩结果已发布", "请查看答辩结果和后续步骤。", round);
        return detail(teacher, round);
    }

    @Transactional
    public Round correct(UUID admin, UUID round, ReasonInput input) {
        UUID student = jdbc.queryForList("SELECT student_id FROM defense_round WHERE id = ?", UUID.class, round)
                .stream().findFirst().orElseThrow(DefenseReviews::roundMissing);
        lockReport(student);
        var target = jdbc.query("""
                SELECT state, current_publication_id, locked_report_version_id FROM defense_round WHERE id = ? FOR UPDATE
                """, (rs, row) -> new Target(student, rs.getString(1), id(rs, "current_publication_id"), false, id(rs, "locked_report_version_id")), round).get(0);
        if (!"PUBLISHED".equals(target.state())) {
            throw conflict("DEFENSE_CORRECTION_UNAVAILABLE", "只有当前已发布的答辩结果可以开启更正");
        }
        if ("CORRECTING".equals(queries.status(student))) {
            throw conflict("DEFENSE_CORRECTION_IN_PROGRESS", "请先完成该生正在进行的结果更正");
        }
        String reason = text(input.reason(), true, "更正原因");
        var cancelled = jdbc.queryForList("""
                UPDATE defense_session_assignment SET state = 'CANCELLED', cancelled_by = ?, cancelled_at = clock_timestamp(),
                    cancellation_reason = ? WHERE student_id = ? AND state = 'ACTIVE' RETURNING id
                """, UUID.class, admin, "因答辩结果更正取消安排", student);
        for (UUID assignment : cancelled) audit(admin, assignment, "ASSIGNMENT_CANCELLED_FOR_CORRECTION", reason, round);
        jdbc.update("""
                UPDATE defense_round SET state = 'CORRECTING', current_publication_id = NULL, ready_notice_id = NULL WHERE id = ?
                """, round);
        UUID event = audit(admin, round, "RESULT_CORRECTION_OPENED", reason, target.publicationId());
        notifications.defense(event, student, "DEFENSE_RESULT_CORRECTING", "答辩结果更正中",
                cancelled.isEmpty() ? "请等待组长重新发布答辩结果。" : "后续场次安排已取消，请等待组长重新发布答辩结果。", round);
        return queries.round(round);
    }

    void notifyReady(UUID round) {
        var leader = jdbc.queryForList("""
                SELECT t.teacher_id FROM defense_round_teacher t JOIN defense_round r ON r.id = t.round_id
                WHERE r.id = ? AND t.leader AND r.state IN ('AWAITING_RESULT', 'CORRECTING')
                  AND NOT EXISTS (
                      SELECT 1 FROM defense_round_teacher member LEFT JOIN defense_score s USING (round_id, teacher_id)
                      WHERE member.round_id = r.id AND coalesce(s.state, 'MISSING') NOT IN ('SUBMITTED', 'LOCKED'))
                """, UUID.class, round).stream().findFirst().orElse(null);
        if (leader == null) return;
        UUID event = UUID.randomUUID();
        if (jdbc.update("UPDATE defense_round SET ready_notice_id = ? WHERE id = ? AND ready_notice_id IS NULL", event, round) == 1) {
            notifications.defense(event, leader, "DEFENSE_RESULT_READY", "答辩结果待确认", "本轮评分已交齐，请确认并发布结果。", round);
        }
    }

    private boolean latestRound(UUID round) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT NOT EXISTS (SELECT 1 FROM defense_round later JOIN defense_round original ON original.id = ?
                WHERE later.student_id = original.student_id AND later.number > original.number AND later.state <> 'CANCELLED')
                """, Boolean.class, round));
    }

    private void closeSupersededTask(UUID actor, UUID student) {
        var closed = jdbc.query("""
                UPDATE report_version v SET lifecycle = 'WITHDRAWN', withdrawn_at = clock_timestamp()
                FROM student_report r WHERE r.student_id = ? AND v.report_id = r.id AND v.lifecycle = 'OPEN'
                RETURNING v.id, v.report_id
                """, (rs, row) -> List.of(id(rs, "id"), id(rs, "report_id")), student);
        for (var item : closed) {
            jdbc.update("""
                    UPDATE student_report SET latest_nonwithdrawn_version_id = (
                        SELECT id FROM report_version WHERE report_id = ? AND lifecycle <> 'WITHDRAWN' ORDER BY number DESC LIMIT 1)
                    WHERE id = ?
                    """, item.get(1), item.get(1));
            jdbc.update("""
                    INSERT INTO report_event(id, actor_id, report_id, version_id, action)
                    VALUES (?, ?, ?, ?, 'REPORT_SUPERSEDED_BY_RESULT')
                    """, UUID.randomUUID(), actor, item.get(1), item.get(0));
        }
    }

    private List<ReviewProgress> reviewers(UUID round) {
        return jdbc.query("""
                SELECT u.name, t.leader, t.teacher_id, s.id, s.state, s.score, s.comment, s.return_reason, s.submitted_at
                FROM defense_round_teacher t JOIN app_user u ON u.id = t.teacher_id
                LEFT JOIN defense_score s USING (round_id, teacher_id)
                WHERE t.round_id = ? ORDER BY t.leader DESC, u.login_name
                """, (rs, row) -> {
            String state = rs.getString("state");
            boolean submitted = ready(state);
            String visibleState = state == null || "DRAFT".equals(state) ? "PENDING" : state;
            return new ReviewProgress(id(rs, "teacher_id"), rs.getString("name"), rs.getBoolean("leader"),
                    visibleState, submitted ? scoreRow(rs) : null);
        }, round);
    }

    private Score ownScore(UUID round, UUID teacher) {
        return jdbc.query("SELECT * FROM defense_score WHERE round_id = ? AND teacher_id = ?",
                (rs, row) -> scoreRow(rs), round, teacher).stream().findFirst().orElse(null);
    }

    private static Score scoreRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Score(id(rs, "id"), id(rs, "teacher_id"), rs.getString("state"), rs.getObject("score", Integer.class),
                rs.getString("comment"), rs.getString("return_reason"), time(rs, "submitted_at"));
    }

    UUID summaryVersion(UUID teacher, UUID round) {
        Target target = teacherTarget(teacher, round, false);
        if ("CANCELLED".equals(target.state())) throw roundMissing();
        return target.reportVersionId();
    }

    private Target teacherTarget(UUID teacher, UUID round, boolean lock) {
        return jdbc.query("""
                SELECT r.student_id, r.state, r.current_publication_id, t.leader, r.locked_report_version_id
                FROM defense_round r JOIN defense_round_teacher t ON t.round_id = r.id
                WHERE r.id = ? AND t.teacher_id = ?
                """ + (lock ? " FOR UPDATE OF r" : ""), (rs, row) -> new Target(id(rs, "student_id"),
                rs.getString("state"), id(rs, "current_publication_id"), rs.getBoolean("leader"), id(rs, "locked_report_version_id")), round, teacher)
                .stream().findFirst().orElseThrow(DefenseReviews::roundMissing);
    }

    private void lockReport(UUID student) {
        jdbc.queryForObject("SELECT id FROM student_report WHERE student_id = ? FOR UPDATE", UUID.class, student);
    }

    private UUID audit(UUID actor, UUID round, String action, String reason, UUID reference) {
        UUID event = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO defense_schedule_event(id, actor_id, entity_id, action, reason, before_value)
                VALUES (?, ?, ?, ?, ?, to_jsonb(?::uuid))
                """, event, actor, round, action, reason, reference);
        return event;
    }

    private static Integer average(List<ReviewProgress> reviews) {
        if (reviews.isEmpty() || reviews.stream().anyMatch(r -> r.score() == null)) return null;
        return (int) Math.round(reviews.stream().mapToInt(r -> r.score().score()).average().orElseThrow());
    }

    private static boolean ready(String state) { return "SUBMITTED".equals(state) || "LOCKED".equals(state); }
    private static boolean canPublish(String state) { return "AWAITING_RESULT".equals(state) || "CORRECTING".equals(state); }

    private static void requireScoring(String state) {
        if (!"IN_PROGRESS".equals(state) && !canPublish(state)) {
            throw conflict("DEFENSE_SCORING_CLOSED", "当前轮次不接受评分变更");
        }
    }

    private static void requireLeader(Target target) {
        if (!target.leader()) throw new ApiException(HttpStatus.FORBIDDEN, "DEFENSE_LEADER_REQUIRED", "只有本轮组长可以执行此操作");
    }

    private static ApiException roundMissing() { return missing("DEFENSE_ROUND_NOT_FOUND", "答辩轮次不存在或无权访问"); }

    private static String text(String value, boolean required, String label) {
        String clean = value == null ? "" : value.strip();
        if ((required && clean.isBlank()) || clean.codePointCount(0, clean.length()) > 1000) {
            throw invalid("请填写" + label + "，最多 1000 字");
        }
        return clean;
    }

    private static ApiException invalid(String message) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "DEFENSE_INVALID_REVIEW", message);
    }
}
