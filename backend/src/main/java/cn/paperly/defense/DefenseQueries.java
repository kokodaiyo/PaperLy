package cn.paperly.defense;

import cn.paperly.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static cn.paperly.defense.DefenseDtos.*;

@Repository
public class DefenseQueries {
    private static final Duration NOTICE = Duration.ofHours(72);
    private static final String SESSION_FROM = """
            FROM defense_session s JOIN defense_group g ON g.id = s.group_id
            """;
    private static final String SESSION_SELECT = """
            SELECT s.*, g.name AS group_name,
                (SELECT count(*) FROM defense_session_assignment a
                 WHERE a.session_id = s.id AND a.state IN ('ACTIVE', 'USED')) AS assigned_count
            """ + SESSION_FROM;
    private static final String ASSIGNMENT_SELECT = """
            SELECT a.*, u.name AS student_name, u.login_name AS student_number,
                   s.starts_at, s.ends_at, s.location, g.name AS group_name, r.state AS round_state
            FROM defense_session_assignment a JOIN app_user u ON u.id = a.student_id
            JOIN defense_session s ON s.id = a.session_id JOIN defense_group g ON g.id = s.group_id
            LEFT JOIN defense_round r ON r.assignment_id = a.id
            """;
    private static final RowMapper<Session> SESSION_ROW = (rs, row) -> new Session(
            id(rs, "id"), id(rs, "group_id"), rs.getString("group_name"), time(rs, "starts_at"), time(rs, "ends_at"),
            rs.getString("location"), time(rs, "booking_opens_at"), time(rs, "booking_closes_at"),
            rs.getString("state"), CAPACITY, rs.getInt("assigned_count"), id(rs, "moved_to_session_id"));
    private static final RowMapper<Assignment> ASSIGNMENT_ROW = (rs, row) -> new Assignment(
            id(rs, "id"), id(rs, "student_id"), rs.getString("student_name"), rs.getString("student_number"),
            rs.getInt("expected_round"), rs.getString("state"), rs.getString("source"), time(rs, "created_at"),
            rs.getString("reason"), id(rs, "replaces_id"), time(rs, "cancelled_at"),
            rs.getString("cancellation_reason"), summary(rs), rs.getString("round_state"));
    private static final RowMapper<Teacher> TEACHER_ROW = (rs, row) -> new Teacher(
            id(rs, "id"), rs.getString("name"), rs.getString("login_name"), rs.getBoolean("leader"), rs.getBoolean("enabled"));

    private final JdbcTemplate jdbc;
    private final Clock clock;

    DefenseQueries(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    List<Group> groups() {
        record Heading(UUID id, String name, UUID leaderId) {}
        return jdbc.query("SELECT id, name, leader_id FROM defense_group ORDER BY lower(name), id",
                (rs, row) -> new Heading(id(rs, "id"), rs.getString("name"), id(rs, "leader_id")))
                .stream().map(g -> group(g.id(), g.name(), g.leaderId())).toList();
    }

    Group group(UUID groupId) {
        return jdbc.query("SELECT id, name, leader_id FROM defense_group WHERE id = ?", (rs, row) ->
                group(id(rs, "id"), rs.getString("name"), id(rs, "leader_id")), groupId)
                .stream().findFirst().orElseThrow(() -> missing("DEFENSE_GROUP_NOT_FOUND", "答辩组不存在"));
    }

    private Group group(UUID groupId, String name, UUID leaderId) {
        var teachers = jdbc.query("""
                SELECT u.*, (u.id = ?) AS leader FROM defense_group_member m JOIN app_user u ON u.id = m.teacher_id
                WHERE m.group_id = ? ORDER BY leader DESC, u.login_name
                """, TEACHER_ROW, leaderId, groupId);
        return new Group(groupId, name, leaderId, teachers);
    }

    public List<Session> sessions() {
        return jdbc.query(SESSION_SELECT + "ORDER BY s.starts_at DESC, g.name, s.id", SESSION_ROW);
    }

    Session session(UUID sessionId) {
        return jdbc.query(SESSION_SELECT + "WHERE s.id = ?", SESSION_ROW, sessionId).stream().findFirst()
                .orElseThrow(() -> missing("DEFENSE_SESSION_NOT_FOUND", "答辩场次不存在或无权访问"));
    }

    List<Assignment> assignments(UUID sessionId, boolean includeCancelled) {
        return jdbc.query(ASSIGNMENT_SELECT + """
                WHERE a.session_id = ? AND (? OR a.state = 'ACTIVE')
                ORDER BY u.login_name, a.created_at DESC, a.id
                """, ASSIGNMENT_ROW, sessionId, includeCancelled);
    }

    Assignment assignment(UUID assignmentId) {
        return jdbc.query(ASSIGNMENT_SELECT + "WHERE a.id = ?", ASSIGNMENT_ROW, assignmentId).stream().findFirst()
                .orElseThrow(() -> missing("DEFENSE_ASSIGNMENT_NOT_FOUND", "答辩安排不存在或无权访问"));
    }

    Assignment bookingByKey(UUID studentId, String requestKey) {
        return jdbc.query(ASSIGNMENT_SELECT + "WHERE a.student_id = ? AND a.booking_request_key = ?",
                ASSIGNMENT_ROW, studentId, requestKey).stream().findFirst().orElse(null);
    }

    private Assignment currentAssignment(UUID studentId) {
        return jdbc.query(ASSIGNMENT_SELECT + """
                WHERE a.student_id = ? AND a.state IN ('ACTIVE', 'USED')
                ORDER BY a.expected_round DESC LIMIT 1
                """, ASSIGNMENT_ROW, studentId).stream().findFirst().orElse(null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Management management(UUID studentId) {
        Instant now = clock.instant();
        var assignment = currentAssignment(studentId);
        String status = status(studentId);
        List<Session> open = "ELIGIBLE".equals(status) ? jdbc.query("""
                WITH open_sessions AS (
                    SELECT * FROM defense_session
                    WHERE state = 'SCHEDULED' AND booking_opens_at <= ? AND booking_closes_at >= ?
                      AND starts_at >= ?
                ), occupancy AS (
                    SELECT a.session_id, count(*) AS assigned_count
                    FROM defense_session_assignment a JOIN open_sessions s ON s.id = a.session_id
                    WHERE a.state IN ('ACTIVE', 'USED')
                    GROUP BY a.session_id
                )
                SELECT s.*, g.name AS group_name, coalesce(o.assigned_count, 0) AS assigned_count
                FROM open_sessions s JOIN defense_group g ON g.id = s.group_id
                LEFT JOIN occupancy o ON o.session_id = s.id
                ORDER BY s.starts_at, g.name, s.id
                """, SESSION_ROW, at(now), at(now), at(now.plus(NOTICE))) : List.of();
        return new Management(now, status, studentAssignment(assignment, now), open);
    }

    private static final String ROUND_SELECT = """
            SELECT r.id, r.number, r.state, r.current_publication_id, r.cancellation_reason,
                   s.id AS session_id, r.locked_group_name AS group_name, s.starts_at, s.ends_at, s.location
            FROM defense_round r JOIN defense_session s ON s.id = r.session_id
            """;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Round> rounds(UUID studentId) {
        return jdbc.query(ROUND_SELECT + " WHERE r.student_id = ? ORDER BY r.number DESC, r.cancelled_at DESC NULLS FIRST",
                this::roundRow, studentId);
    }

    Round round(UUID roundId) {
        return jdbc.query(ROUND_SELECT + " WHERE r.id = ?", this::roundRow, roundId).stream().findFirst()
                .orElseThrow(() -> missing("DEFENSE_ROUND_NOT_FOUND", "答辩轮次不存在或无权访问"));
    }

    private Round roundRow(ResultSet rs, int row) throws SQLException {
        UUID publication = id(rs, "current_publication_id");
        var result = publication == null ? null : publication(publication);
        return new Round(id(rs, "id"), rs.getInt("number"), rs.getString("state"), summary(rs), result,
                rs.getString("cancellation_reason"));
    }

    public PublishedResult currentPublication(UUID roundId) {
        var ids = jdbc.queryForList("""
                SELECT current_publication_id FROM defense_round WHERE id = ? AND current_publication_id IS NOT NULL
                """, UUID.class, roundId);
        return ids.isEmpty() ? null : publication(ids.get(0));
    }

    private PublishedResult publication(UUID publication) {
        var opinions = jdbc.query("""
                SELECT teacher_id, teacher_name, leader, comment FROM defense_publication_score
                WHERE publication_id = ? ORDER BY leader DESC, teacher_name, teacher_id
                """, (rs, row) -> new TeacherOpinion(id(rs, "teacher_id"), rs.getString("teacher_name"),
                rs.getBoolean("leader"), rs.getString("comment")), publication);
        return jdbc.queryForObject("""
                SELECT * FROM defense_result_publication WHERE id = ?
                """, (rs, row) -> new PublishedResult(publication, rs.getInt("revision"),
                Outcome.valueOf(rs.getString("outcome")), rs.getInt("final_score"), rs.getString("group_opinion"),
                rs.getString("group_name"), time(rs, "published_at"), opinions), publication);
    }

    public StudentProgress progress(UUID studentId) {
        return new StudentProgress(status(studentId), studentAssignment(currentAssignment(studentId), clock.instant()), rounds(studentId));
    }

    public List<RoundAudit> correctionHistory(UUID studentId) {
        return jdbc.queryForList("""
                SELECT r.id FROM defense_round r WHERE r.student_id = ? AND EXISTS (
                    SELECT 1 FROM defense_schedule_event e WHERE e.entity_id = r.id AND e.action = 'RESULT_CORRECTION_OPENED')
                ORDER BY r.number DESC
                """, UUID.class, studentId).stream().map(round -> {
            var previous = jdbc.queryForList("""
                    SELECT p.id FROM defense_result_publication p JOIN defense_round r ON r.id = p.round_id
                    WHERE r.id = ? AND p.id IS DISTINCT FROM r.current_publication_id ORDER BY p.revision DESC
                    """, UUID.class, round).stream().map(this::publication).toList();
            var events = jdbc.query("""
                    SELECT u.name, e.reason, e.created_at
                    FROM defense_schedule_event e JOIN app_user u ON u.id = e.actor_id
                    WHERE e.entity_id = ? AND e.action = 'RESULT_CORRECTION_OPENED' ORDER BY e.created_at DESC
                    """, (rs, row) -> new CorrectionEvent(rs.getString("name"), rs.getString("reason"),
                    time(rs, "created_at")), round);
            return new RoundAudit(round, previous, events);
        }).toList();
    }

    public String status(UUID studentId) {
        return jdbc.queryForObject("SELECT status FROM defense_student_progress WHERE user_id = ?", String.class, studentId);
    }

    String reportStatus(UUID studentId) {
        return jdbc.query("""
                SELECT v.status FROM student_report p JOIN report_version_history v ON v.id = p.latest_nonwithdrawn_version_id
                WHERE p.student_id = ?
                """, (rs, row) -> rs.getString(1), studentId).stream().findFirst().orElse("NOT_SUBMITTED");
    }

    List<Session> teacherSessions(UUID teacherId) {
        return jdbc.query(SESSION_SELECT + """
                JOIN defense_session_teacher t ON t.session_id = s.id
                WHERE t.teacher_id = ? AND s.state <> 'MOVED' ORDER BY s.starts_at DESC, g.name, s.id
                """, SESSION_ROW, teacherId);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TeacherSession teacherSession(UUID teacherId, UUID sessionId) {
        var session = jdbc.query(SESSION_SELECT + """
                JOIN defense_session_teacher t ON t.session_id = s.id
                WHERE t.teacher_id = ? AND s.id = ? AND s.state <> 'MOVED'
                """, SESSION_ROW, teacherId, sessionId).stream().findFirst()
                .orElseThrow(() -> missing("DEFENSE_SESSION_NOT_FOUND", "答辩场次不存在或无权访问"));
        var students = jdbc.query("""
                SELECT a.student_id, u.name, u.login_name, a.expected_round, v.id AS version_id, v.pdf_file_id,
                       r.id AS round_id, r.state AS round_state, score.state AS score_state
                FROM defense_session_assignment a JOIN app_user u ON u.id = a.student_id
                JOIN student_report p ON p.student_id = a.student_id
                LEFT JOIN defense_round r ON r.assignment_id = a.id
                LEFT JOIN report_version v ON v.id = CASE WHEN r.id IS NULL THEN p.current_defense_version_id
                                                          ELSE r.locked_report_version_id END
                LEFT JOIN defense_score score ON score.round_id = r.id AND score.teacher_id = ?
                WHERE a.session_id = ? AND a.state IN ('ACTIVE', 'USED') ORDER BY u.login_name
                """, (rs, row) -> new TeacherStudent(id(rs, "student_id"), rs.getString("name"), rs.getString("login_name"),
                        rs.getInt("expected_round"), id(rs, "version_id"), id(rs, "pdf_file_id"),
                        id(rs, "round_id"), rs.getString("round_state"), rs.getString("score_state")), teacherId, sessionId);
        return new TeacherSession(session, teachers(sessionId), students);
    }

    List<Teacher> teachers(UUID sessionId) {
        return jdbc.query("""
                SELECT u.*, t.leader FROM defense_session_teacher t JOIN app_user u ON u.id = t.teacher_id
                WHERE t.session_id = ? ORDER BY t.leader DESC, u.login_name
                """, TEACHER_ROW, sessionId);
    }

    static StudentAssignment studentAssignment(Assignment a, Instant now) {
        return a == null ? null : new StudentAssignment(a.id(), a.state(), a.roundNumber(), a.session(),
                "ACTIVE".equals(a.state()) && a.roundNumber() == 1 && hasNotice(a.session().startsAt(), now));
    }

    static boolean hasNotice(Instant startsAt, Instant now) {
        return !startsAt.isBefore(now.plus(NOTICE));
    }

    static java.sql.Timestamp at(Instant instant) { return java.sql.Timestamp.from(instant); }

    static ApiException missing(String code, String message) { return new ApiException(HttpStatus.NOT_FOUND, code, message); }
    static ApiException conflict(String code, String message) { return new ApiException(HttpStatus.CONFLICT, code, message); }

    static UUID id(ResultSet rs, String column) throws SQLException { return rs.getObject(column, UUID.class); }
    static Instant time(ResultSet rs, String column) throws SQLException {
        var value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static SessionSummary summary(ResultSet rs) throws SQLException {
        return new SessionSummary(id(rs, "session_id"), rs.getString("group_name"), time(rs, "starts_at"),
                time(rs, "ends_at"), rs.getString("location"));
    }
}
