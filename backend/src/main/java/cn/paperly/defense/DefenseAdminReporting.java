package cn.paperly.defense;

import cn.paperly.identity.CurrentUser;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static cn.paperly.defense.DefenseDtos.CAMPUS_ZONE;
import static cn.paperly.defense.DefenseQueries.missing;

@RestController
@RequestMapping("/api/v1/admin")
class DefenseAdminReporting {
    private static final DateTimeFormatter CAMPUS_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(CAMPUS_ZONE);
    private static final Map<String, String> STATUS_LABELS = Map.ofEntries(
            Map.entry("NOT_SUBMITTED", "未提交"), Map.entry("PENDING_REVIEW", "待指导审核"),
            Map.entry("ELIGIBLE", "审核通过待预约"), Map.entry("CHANGES_REQUESTED", "待修改"),
            Map.entry("BOOKED", "已安排待答辩"), Map.entry("IN_PROGRESS", "答辩中"),
            Map.entry("AWAITING_RESULT", "待结果发布"), Map.entry("ACTIVE", "已安排"),
            Map.entry("CANCELLED", "已取消"), Map.entry("USED", "已使用"),
            Map.entry("CORRECTING", "结果更正中"), Map.entry("COMPLETED", "开题完成"),
            Map.entry("REVISION_REQUIRED", "答辩后待修改"), Map.entry("AWAITING_REVISION_REVIEW", "答辩后待指导验收"),
            Map.entry("AWAITING_FOLLOWUP_REVIEW", "后续答辩前待指导审核"),
            Map.entry("AWAITING_FOLLOWUP_ASSIGNMENT", "待安排后续答辩"),
            Map.entry("AWAITING_REASSIGNMENT", "待重新安排答辩"));
    private final CurrentUser current;
    private final JdbcTemplate jdbc;
    private final DefenseQueries queries;

    DefenseAdminReporting(CurrentUser current, JdbcTemplate jdbc, DefenseQueries queries) {
        this.current = current;
        this.jdbc = jdbc;
        this.queries = queries;
    }

    public record Count(String status, int count) {}
    public record TeacherWork(String teacherName, String teacherNumber, int scheduledSessions, int pendingScores,
                              int submittedScores, int readyToPublish) {}
    public record Overview(List<Count> students, List<Count> sessions, int pendingAdvisorReviews, List<TeacherWork> teacherWork) {}

    @GetMapping("/overview")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Overview overview() {
        current.requireRole("ADMIN");
        var students = jdbc.query("SELECT status, count(*) FROM defense_student_progress WHERE enabled GROUP BY status ORDER BY status",
                (rs, row) -> new Count(rs.getString(1), rs.getInt(2)));
        var sessions = jdbc.query("SELECT state, count(*) FROM defense_session GROUP BY state ORDER BY state",
                (rs, row) -> new Count(rs.getString(1), rs.getInt(2)));
        var teacherWork = jdbc.query("""
                SELECT u.name, u.login_name, coalesce(s.scheduled, 0) AS scheduled, coalesce(r.pending, 0) AS pending,
                       coalesce(r.submitted, 0) AS submitted, coalesce(r.ready, 0) AS ready
                FROM app_user u
                LEFT JOIN (
                    SELECT t.teacher_id, count(*) AS scheduled FROM defense_session_teacher t
                    JOIN defense_session ds ON ds.id = t.session_id WHERE ds.state = 'SCHEDULED' GROUP BY t.teacher_id
                ) s ON s.teacher_id = u.id
                LEFT JOIN (
                    SELECT t.teacher_id,
                           count(*) FILTER (WHERE dr.state IN ('IN_PROGRESS', 'AWAITING_RESULT', 'CORRECTING')
                               AND coalesce(sc.state, 'PENDING') NOT IN ('SUBMITTED', 'LOCKED')) AS pending,
                           count(*) FILTER (WHERE sc.state IN ('SUBMITTED', 'LOCKED')) AS submitted,
                           count(*) FILTER (WHERE t.leader AND dr.state IN ('AWAITING_RESULT', 'CORRECTING') AND NOT EXISTS (
                               SELECT 1 FROM defense_round_teacher rt LEFT JOIN defense_score rs USING (round_id, teacher_id)
                               WHERE rt.round_id = dr.id AND coalesce(rs.state, 'PENDING') NOT IN ('SUBMITTED', 'LOCKED'))) AS ready
                    FROM defense_round_teacher t JOIN defense_round dr ON dr.id = t.round_id
                    LEFT JOIN defense_score sc USING (round_id, teacher_id)
                    WHERE dr.state <> 'CANCELLED' GROUP BY t.teacher_id
                ) r ON r.teacher_id = u.id
                WHERE s.teacher_id IS NOT NULL OR r.teacher_id IS NOT NULL ORDER BY u.login_name
                """, (rs, row) -> new TeacherWork(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getInt(4),
                rs.getInt(5), rs.getInt(6)));
        return new Overview(students, sessions, jdbc.queryForObject("""
                SELECT count(*) FROM report_version v JOIN student_report r ON r.id = v.report_id
                JOIN app_user u ON u.id = r.student_id
                WHERE v.lifecycle = 'OPEN' AND u.enabled
                """, Integer.class), teacherWork);
    }

    @GetMapping("/exports/{type}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<byte[]> export(@PathVariable String type) throws IOException {
        current.requireRole("ADMIN");
        try (var book = new SXSSFWorkbook(100); var output = new ByteArrayOutputStream()) {
            switch (type) {
                case "students" -> {
                    var sheet = new ExportSheet(book, "学生名单", "学号", "姓名", "学院", "专业", "班级", "指导老师");
                    jdbc.query("SELECT * FROM defense_student_progress ORDER BY student_number", rs -> {
                        sheet.row(rs.getString("student_number"), rs.getString("name"), rs.getString("college"),
                                rs.getString("major"), rs.getString("class_name"), rs.getString("advisor_name"));
                    });
                }
                case "progress" -> {
                    var sheet = new ExportSheet(book, "答辩进度", "学号", "姓名", "进度", "答辩组", "开始时间", "地点");
                    jdbc.query("SELECT * FROM defense_student_progress ORDER BY student_number", rs -> {
                        var start = DefenseQueries.time(rs, "starts_at");
                        sheet.row(rs.getString("student_number"), rs.getString("name"), label(rs.getString("status")),
                                rs.getString("group_name"), start == null ? null : CAMPUS_TIME.format(start), rs.getString("location"));
                    });
                }
                case "groups" -> {
                    var sheet = new ExportSheet(book, "答辩分组", "答辩组", "工号", "老师", "组长");
                    for (var group : queries.groups()) {
                        for (var teacher : group.members()) sheet.row(group.name(), teacher.loginName(), teacher.name(),
                                teacher.leader() ? "是" : "否");
                    }
                }
                case "assignments" -> {
                    var sheet = new ExportSheet(book, "答辩安排", "答辩组", "开始时间", "地点", "学号", "姓名", "轮次", "状态");
                    for (var session : queries.sessions()) {
                        for (var row : queries.assignments(session.id(), true)) sheet.row(session.groupName(),
                                CAMPUS_TIME.format(session.startsAt()), session.location(), row.studentNumber(),
                                row.studentName(), Integer.toString(row.roundNumber()), label(row.state()));
                    }
                }
                default -> throw missing("DEFENSE_EXPORT_NOT_FOUND", "导出类型不存在");
            }
            book.write(output);
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename("paperly-" + type + ".xlsx", StandardCharsets.UTF_8).build().toString())
                    .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .body(output.toByteArray());
        }
    }

    private static String label(String status) { return STATUS_LABELS.getOrDefault(status, status); }

    private static final class ExportSheet {
        private final org.apache.poi.ss.usermodel.Sheet sheet;
        private int nextRow;

        ExportSheet(SXSSFWorkbook book, String name, String... headers) {
            sheet = book.createSheet(name);
            sheet.createFreezePane(0, 1);
            for (int i = 0; i < headers.length; i++) sheet.setColumnWidth(i, 22 * 256);
            row(headers);
        }

        void row(String... values) {
            var row = sheet.createRow(nextRow++);
            for (int i = 0; i < values.length; i++) row.createCell(i).setCellValue(values[i] == null ? "" : values[i]);
        }
    }
}
