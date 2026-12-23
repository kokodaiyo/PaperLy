package cn.paperly.defense;

import cn.paperly.common.ApiException;
import cn.paperly.notification.NotificationOutbox;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static cn.paperly.defense.DefenseDtos.*;
import static cn.paperly.defense.DefenseQueries.*;

@Service
class DefenseSchedule {
    private final JdbcTemplate jdbc;
    private final DefenseQueries queries;
    private final NotificationOutbox notifications;
    private final ObjectMapper json;
    private final Clock clock;

    DefenseSchedule(JdbcTemplate jdbc, DefenseQueries queries, NotificationOutbox notifications,
                    ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.queries = queries;
        this.notifications = notifications;
        this.json = json;
        this.clock = clock;
    }

    @Transactional
    public Group saveGroup(UUID actor, UUID groupId, GroupInput input) {
        boolean create = groupId == null;
        if (create) groupId = UUID.randomUUID();
        else lockGroup(groupId);
        Group before = create ? null : queries.group(groupId);
        String reason = create ? null : requiredReason(input.reason());
        var members = new HashSet<>(input.memberIds());
        if (members.size() != input.memberIds().size() || !members.contains(input.leaderId())) {
            throw invalid("DEFENSE_INVALID_MEMBERS", "组长必须在成员中，成员不能重复");
        }
        for (UUID teacher : members.stream().sorted().toList()) {
            if (jdbc.queryForList("""
                    SELECT id FROM app_user WHERE id = ? AND role = 'TEACHER' AND enabled FOR SHARE
                    """, UUID.class, teacher).isEmpty()) {
                throw invalid("DEFENSE_INVALID_MEMBERS", "答辩组成员必须是已启用的老师账号");
            }
        }
        try {
            if (create) jdbc.update("INSERT INTO defense_group(id, name, leader_id) VALUES (?, ?, ?)",
                    groupId, input.name().strip(), input.leaderId());
            else jdbc.update("UPDATE defense_group SET name = ?, leader_id = ? WHERE id = ?",
                    input.name().strip(), input.leaderId(), groupId);
        } catch (DuplicateKeyException e) {
            throw conflict("DEFENSE_GROUP_NAME_TAKEN", "该答辩组名称已存在");
        }
        jdbc.update("DELETE FROM defense_group_member WHERE group_id = ?", groupId);
        for (UUID teacher : members) {
            jdbc.update("INSERT INTO defense_group_member(group_id, teacher_id) VALUES (?, ?)", groupId, teacher);
        }
        var futureSessions = jdbc.queryForList("""
                SELECT id FROM defense_session WHERE group_id = ? AND state = 'SCHEDULED' AND starts_at > ?
                ORDER BY id FOR UPDATE
                """, UUID.class, groupId, at(clock.instant()));
        for (UUID sessionId : futureSessions) {
            if (queries.session(sessionId).startsAt().isAfter(clock.instant())) copyGroupRoster(sessionId, groupId);
        }
        var after = queries.group(groupId);
        event(actor, groupId, create ? "GROUP_CREATED" : "GROUP_UPDATED", reason, before, after);
        return after;
    }

    @Transactional
    public Session saveSession(UUID actor, UUID sessionId, SessionInput input) {
        lockGroup(input.groupId());
        boolean create = sessionId == null;
        Session before = null;
        List<Teacher> previousTeachers = List.of();
        if (create) sessionId = UUID.randomUUID();
        else {
            lockSessions(sessionId);
            before = queries.session(sessionId);
            requireFuture(before, clock.instant());
            previousTeachers = queries.teachers(sessionId);
        }
        String reason = create ? null : requiredReason(input.reason());
        writeSession(sessionId, input, create);
        if (create || !before.groupId().equals(input.groupId())) copyGroupRoster(sessionId, input.groupId());
        var after = queries.session(sessionId);
        UUID eventId = event(actor, sessionId, create ? "SESSION_CREATED" : "SESSION_UPDATED", reason,
                create ? null : new TeacherSession(before, previousTeachers, List.of()),
                new TeacherSession(after, queries.teachers(sessionId), List.of()));
        if (create) {
            for (var teacher : queries.teachers(sessionId)) {
                notifications.defense(eventId, teacher.id(), "DEFENSE_TEACHER_SESSION", "有一场新的答辩安排",
                        "请查看答辩场次和学生名单。", sessionId);
            }
        }
        return after;
    }

    @Transactional
    public StudentAssignment book(UUID student, UUID sessionId, String requestKey) {
        lockSessions(sessionId);
        lockReport(student);
        Instant now = clock.instant();
        if (requestKey != null) {
            var replay = queries.bookingByKey(student, requestKey);
            if (replay != null) {
                if (!replay.session().id().equals(sessionId)) {
                    throw conflict("DEFENSE_BOOKING_KEY_REUSED", "此请求编号已用于其他场次，请重新选择场次预约");
                }
                return studentAssignment(replay, now);
            }
        }
        var session = queries.session(sessionId);
        requireFuture(session, now);
        var existing = existingFirst(student);
        if (existing != null) {
            if (requestKey == null) {
                var assignment = queries.assignment(existing);
                if ("ACTIVE".equals(assignment.state()) && "STUDENT".equals(assignment.source())
                        && assignment.session().id().equals(sessionId)) return studentAssignment(assignment, now);
            }
            throw conflict("DEFENSE_ALREADY_ASSIGNED", "你已有首次答辩安排");
        }
        if (now.isBefore(session.bookingOpensAt()) || now.isAfter(session.bookingClosesAt())) {
            throw conflict("DEFENSE_BOOKING_CLOSED", "当前不在该场次的预约开放时间内");
        }
        requireNotice(session, now);
        requireApproval(student);
        if ("AWAITING_REASSIGNMENT".equals(queries.status(student))) {
            throw conflict("DEFENSE_ADMIN_ASSIGNMENT", "原轮次已取消，请联系管理员重新安排");
        }
        var assignment = insert(sessionId, student, 1, student, "STUDENT", null, null, requestKey);
        notifyStudent(assignment.id(), assignment, "答辩预约成功");
        return studentAssignment(assignment, now);
    }

    @Transactional
    public void cancelBooking(UUID student, UUID assignmentId) {
        var firstRead = queries.assignment(assignmentId);
        if (!firstRead.studentId().equals(student)) throw missing("DEFENSE_ASSIGNMENT_NOT_FOUND", "答辩安排不存在或无权访问");
        lockSessions(firstRead.session().id());
        lockReport(firstRead.studentId());
        var assignment = queries.assignment(assignmentId);
        if (assignment.roundNumber() > 1) throw conflict("DEFENSE_ADMIN_ASSIGNMENT", "后续答辩请联系管理员调整");
        requireActive(assignment);
        var session = queries.session(assignment.session().id());
        Instant now = clock.instant();
        requireFuture(session, now);
        requireNotice(session, now);
        cancel(assignment, student, null);
    }

    @Transactional
    public Assignment assign(UUID actor, AssignmentInput input) {
        lockSessions(input.sessionId());
        lockReport(input.studentId());
        requireFuture(queries.session(input.sessionId()), clock.instant());
        var existing = jdbc.queryForList("""
                SELECT id FROM defense_session_assignment WHERE student_id = ? AND state = 'ACTIVE'
                """, UUID.class, input.studentId()).stream().findFirst().orElse(null);
        if (existing != null) {
            var assignment = queries.assignment(existing);
            if ("ADMIN".equals(assignment.source()) && assignment.session().id().equals(input.sessionId())) return assignment;
            throw conflict("DEFENSE_ALREADY_ASSIGNED", "该生已有答辩安排，请从安排名单调整");
        }
        String status = queries.status(input.studentId());
        int nextRound = jdbc.queryForObject("""
                SELECT coalesce(max(number), 0) + 1 FROM defense_round WHERE student_id = ? AND state <> 'CANCELLED'
                """, Integer.class, input.studentId());
        if (nextRound == 1) requireApproval(input.studentId());
        else if (!"AWAITING_FOLLOWUP_ASSIGNMENT".equals(status)) {
            throw conflict("DEFENSE_FOLLOWUP_NOT_READY", "学生修改报告并通过指导审核后才能安排后续答辩");
        }
        var assignment = insert(input.sessionId(), input.studentId(), nextRound, actor, "ADMIN", input.reason().strip(), null, null);
        notifyStudent(assignment.id(), assignment, "管理员已安排答辩");
        return assignment;
    }

    @Transactional
    public Assignment move(UUID actor, UUID assignmentId, ChangeInput input) {
        var before = queries.assignment(assignmentId);
        lockSessions(before.session().id(), input.sessionId());
        lockReportRow(before.studentId());
        before = queries.assignment(assignmentId);
        requireActive(before);
        Instant now = clock.instant();
        requireFuture(queries.session(before.session().id()), now);
        requireFuture(queries.session(input.sessionId()), now);
        if (before.session().id().equals(input.sessionId())) {
            throw invalid("DEFENSE_SAME_SESSION", "请选择另一个答辩场次");
        }
        var moved = replace(actor, before, input.sessionId(), input.reason().strip());
        if (!Boolean.FALSE.equals(input.notifyStudent())) notifyStudent(moved.id(), moved, "答辩场次已调整");
        return moved;
    }

    @Transactional
    public void cancelAssignment(UUID actor, UUID assignmentId, CancellationInput input) {
        var before = queries.assignment(assignmentId);
        lockSessions(before.session().id());
        lockReportRow(before.studentId());
        before = queries.assignment(assignmentId);
        if ("USED".equals(before.state())) {
            if (jdbc.update("""
                    UPDATE defense_round SET state = 'CANCELLED', cancellation_reason = ?, cancelled_at = clock_timestamp()
                    WHERE assignment_id = ? AND state IN ('IN_PROGRESS', 'AWAITING_RESULT')
                    """, input.reason().strip(), assignmentId) != 1) {
                throw conflict("DEFENSE_ROUND_NOT_CANCELLABLE", "只有尚未发布结果的轮次可以取消");
            }
            event(actor, assignmentId, "ROUND_CANCELLED", input.reason().strip(), null, null);
        } else {
            requireActive(before);
        }
        UUID eventId = cancel(before, actor, input.reason().strip());
        if (!Boolean.FALSE.equals(input.notifyStudent())) {
            notifications.defense(eventId, before.studentId(), "DEFENSE_STUDENT_ASSIGNMENT", "答辩安排已取消",
                    "请查看答辩管理页面或联系管理员重新安排。", before.id());
        }
    }

    @Transactional
    public Session postpone(UUID actor, UUID sessionId, PostponeInput input) {
        if ((input.targetSessionId() == null) == (input.schedule() == null)) {
            throw invalid("DEFENSE_INVALID_POSTPONEMENT", "请选择修改本场时间地点或将整场移到另一场");
        }
        if (sessionId.equals(input.targetSessionId())) throw invalid("DEFENSE_SAME_SESSION", "请选择另一个答辩场次");
        if (input.schedule() == null) lockSessions(sessionId, input.targetSessionId());
        else {
            lockGroup(input.schedule().groupId());
            lockSessions(sessionId);
        }
        var before = queries.session(sessionId);
        Instant now = clock.instant();
        requireFuture(before, now);
        jdbc.queryForList("""
                SELECT p.id FROM student_report p JOIN defense_session_assignment a ON a.student_id = p.student_id
                WHERE a.session_id = ? AND a.state = 'ACTIVE' ORDER BY p.id FOR UPDATE OF p
                """, UUID.class, sessionId);
        var students = queries.assignments(sessionId, false);
        var teachers = new HashSet<>(queries.teachers(sessionId).stream().map(Teacher::id).toList());
        Session after;
        if (input.schedule() != null) {
            if (!before.groupId().equals(input.schedule().groupId())) {
                throw invalid("DEFENSE_INVALID_POSTPONEMENT", "保留本场名单时请保留原答辩组");
            }
            writeSession(sessionId, input.schedule(), false);
            after = queries.session(sessionId);
        } else {
            var target = queries.session(input.targetSessionId());
            requireFuture(target, now);
            if (target.assignedCount() + students.size() > CAPACITY) throw full();
            for (var student : students) replace(actor, student, target.id(), input.reason().strip());
            jdbc.update("UPDATE defense_session SET state = 'MOVED', moved_to_session_id = ? WHERE id = ?", target.id(), sessionId);
            after = queries.session(target.id());
            queries.teachers(target.id()).forEach(teacher -> teachers.add(teacher.id()));
        }
        UUID eventId = event(actor, sessionId, "SESSION_POSTPONED", input.reason().strip(), before, after);
        for (var student : students) {
            notifications.defense(eventId, student.studentId(), "DEFENSE_STUDENT_ASSIGNMENT", "答辩场次已延期",
                    "请查看最新的答辩时间和地点。", after.id());
        }
        for (UUID teacher : teachers) {
            notifications.defense(eventId, teacher, "DEFENSE_TEACHER_POSTPONED", "答辩场次已延期",
                    "请查看最新的答辩安排。", after.id());
        }
        return after;
    }

    private void writeSession(UUID id, SessionInput input, boolean create) {
        Instant starts = input.period().startsOn(input.date());
        Instant ends = input.period().endsOn(input.date());
        if (input.date().getYear() < 2000 || input.date().getYear() > 9999 || !starts.isAfter(clock.instant())
                || input.bookingOpensAt().isAfter(input.bookingClosesAt()) || input.bookingClosesAt().isAfter(starts)) {
            throw invalid("DEFENSE_INVALID_SCHEDULE", "场次必须在未来，预约开放时间不得晚于截止，截止不得晚于场次开始");
        }
        try {
            if (create) jdbc.update("""
                    INSERT INTO defense_session(group_id, starts_at, ends_at, location, booking_opens_at, booking_closes_at, id)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, input.groupId(), at(starts), at(ends), input.location().strip(),
                    at(input.bookingOpensAt()), at(input.bookingClosesAt()), id);
            else jdbc.update("""
                    UPDATE defense_session SET group_id = ?, starts_at = ?, ends_at = ?, location = ?,
                        booking_opens_at = ?, booking_closes_at = ? WHERE id = ?
                    """, input.groupId(), at(starts), at(ends), input.location().strip(),
                    at(input.bookingOpensAt()), at(input.bookingClosesAt()), id);
        } catch (DuplicateKeyException e) {
            throw conflict("DEFENSE_SLOT_TAKEN", "该答辩组在这个时段已有场次");
        }
    }

    private void copyGroupRoster(UUID sessionId, UUID groupId) {
        jdbc.update("DELETE FROM defense_session_teacher WHERE session_id = ?", sessionId);
        jdbc.update("""
                INSERT INTO defense_session_teacher(session_id, teacher_id, leader)
                SELECT ?, m.teacher_id, m.teacher_id = g.leader_id FROM defense_group_member m
                JOIN defense_group g ON g.id = m.group_id WHERE m.group_id = ?
                """, sessionId, groupId);
    }

    private void lockGroup(UUID groupId) {
        if (jdbc.queryForList("SELECT id FROM defense_group WHERE id = ? FOR UPDATE", UUID.class, groupId).isEmpty()) {
            throw missing("DEFENSE_GROUP_NOT_FOUND", "答辩组不存在");
        }
    }

    private void lockSessions(UUID... ids) {
        // PostgreSQL's UUID order is also used by roster updates.
        var requested = Stream.of(ids).distinct().toList();
        var locked = jdbc.queryForList("""
                SELECT id FROM defense_session WHERE id IN (?, ?) ORDER BY id FOR UPDATE
                """, UUID.class, requested.get(0), requested.get(requested.size() - 1));
        if (locked.size() != requested.size()) throw missing("DEFENSE_SESSION_NOT_FOUND", "答辩场次不存在");
    }

    private void lockReportRow(UUID studentId) {
        jdbc.queryForList("SELECT id FROM student_report WHERE student_id = ? FOR UPDATE", UUID.class, studentId);
    }

    private void lockReport(UUID studentId) {
        lockReportRow(studentId);
        if (jdbc.queryForList("""
                SELECT u.id FROM app_user u JOIN student_profile p ON p.user_id = u.id
                WHERE u.id = ? AND u.enabled FOR SHARE OF u
                """, UUID.class, studentId).isEmpty()) throw missing("STUDENT_NOT_FOUND", "学生不存在或账号已停用");
    }

    private UUID existingFirst(UUID studentId) {
        return jdbc.queryForList("""
                SELECT id FROM defense_session_assignment WHERE student_id = ? AND expected_round = 1
                  AND state IN ('ACTIVE', 'USED')
                """, UUID.class, studentId).stream().findFirst().orElse(null);
    }

    private Assignment insert(UUID session, UUID student, int round, UUID actor, String source, String reason,
                              UUID replaces, String requestKey) {
        UUID id = UUID.randomUUID();
        int inserted = jdbc.update("""
                INSERT INTO defense_session_assignment(id, session_id, student_id, expected_round, seat_number,
                                                       created_by, source, reason, replaces_id, booking_request_key)
                SELECT ?, ?, ?, ?, seat, ?, ?, ?, ?, ? FROM generate_series(1, 9) seat
                WHERE NOT EXISTS (SELECT 1 FROM defense_session_assignment
                    WHERE session_id = ? AND seat_number = seat AND state IN ('ACTIVE', 'USED'))
                ORDER BY seat LIMIT 1
                """, id, session, student, round, actor, source, reason, replaces, requestKey, session);
        if (inserted == 0) throw full();
        var assignment = queries.assignment(id);
        event(actor, id, "ASSIGNMENT_CREATED", reason, null, assignment);
        return assignment;
    }

    private Assignment replace(UUID actor, Assignment before, UUID target, String reason) {
        cancel(before, actor, reason);
        return insert(target, before.studentId(), before.roundNumber(), actor, "ADMIN", reason, before.id(), null);
    }

    private UUID cancel(Assignment before, UUID actor, String reason) {
        jdbc.update("""
                UPDATE defense_session_assignment SET state = 'CANCELLED', cancelled_at = clock_timestamp(),
                    cancelled_by = ?, cancellation_reason = ? WHERE id = ?
                """, actor, reason, before.id());
        return event(actor, before.id(), "ASSIGNMENT_CANCELLED", reason, before, queries.assignment(before.id()));
    }

    private void notifyStudent(UUID eventId, Assignment assignment, String title) {
        notifications.defense(eventId, assignment.studentId(), "DEFENSE_STUDENT_ASSIGNMENT", title,
                "请查看答辩管理中的时间和地点。", assignment.id());
    }

    private UUID event(UUID actor, UUID subject, String action, String reason, Object before, Object after) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO defense_schedule_event(id, actor_id, entity_id, action, reason, before_value, after_value)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
                """, id, actor, subject, action, reason, encode(before), encode(after));
        return id;
    }

    private String encode(Object value) {
        if (value == null) return null;
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Could not serialize defense audit event", e); }
    }

    private static String requiredReason(String reason) {
        if (reason == null || reason.isBlank()) throw invalid("DEFENSE_REASON_REQUIRED", "请填写调整原因");
        return reason.strip();
    }

    private void requireApproval(UUID student) {
        if (!"APPROVED".equals(queries.reportStatus(student))) {
            throw conflict("DEFENSE_REPORT_NOT_APPROVED", "最新一份未撤回的正式报告须先通过指导老师审核");
        }
    }

    private static void requireFuture(Session session, Instant now) {
        if (!"SCHEDULED".equals(session.state()) || !session.startsAt().isAfter(now)) {
            throw conflict("DEFENSE_SESSION_UNAVAILABLE", "答辩场次已开始或已改期");
        }
    }

    private static void requireNotice(Session session, Instant now) {
        if (!hasNotice(session.startsAt(), now)) {
            throw conflict("DEFENSE_NOTICE_REQUIRED", "距离场次开始不足 72 小时，请联系管理员");
        }
    }

    private static void requireActive(Assignment assignment) {
        if (!"ACTIVE".equals(assignment.state())) {
            throw conflict("DEFENSE_ASSIGNMENT_INACTIVE", "该答辩安排已取消或已使用，请刷新名单");
        }
    }

    private static ApiException full() { return conflict("DEFENSE_SESSION_FULL", "目标场次没有足够名额"); }
    private static ApiException invalid(String code, String message) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, code, message);
    }
}
