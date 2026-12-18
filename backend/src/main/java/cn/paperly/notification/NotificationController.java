package cn.paperly.notification;

import cn.paperly.common.ApiException;
import cn.paperly.identity.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/me/notifications")
public class NotificationController {
    public record Notification(UUID id, String kind, String title, String summary, UUID targetId, String path,
                               Instant occurredAt, Instant readAt) {}
    public record NotificationPage(List<Notification> items, long total, int page, int size, long unreadCount) {}

    private final JdbcTemplate jdbc;
    private final CurrentUser current;

    public NotificationController(JdbcTemplate jdbc, CurrentUser current) {
        this.jdbc = jdbc;
        this.current = current;
    }

    @GetMapping
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public NotificationPage list(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        if (page < 0 || page > 100000 || size < 1 || size > 100) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAGE", "页码或每页数量有误");
        }
        UUID userId = current.get().id();
        var items = jdbc.query("""
                SELECT * FROM user_notification WHERE recipient_id = ?
                ORDER BY occurred_at DESC, id DESC LIMIT ? OFFSET ?
                """, (rs, row) -> {
            UUID target = rs.getObject("target_id", UUID.class);
            String kind = rs.getString("kind");
            String path = switch (kind) {
                case "REPORT_SUBMITTED" -> "#/advisor/tasks/" + target;
                case "REPORT_REVIEWED" -> "#/opening-report/detail/versions/" + target;
                case "DEFENSE_STUDENT_ASSIGNMENT", "DEFENSE_RESULT_PUBLISHED", "DEFENSE_RESULT_CORRECTING" -> "#/defense";
                case "DEFENSE_SCORE_RETURNED", "DEFENSE_RESULT_READY" -> "#/defense-teacher/rounds/" + target;
                case "DEFENSE_TEACHER_SESSION" -> "#/defense-teacher/sessions/" + target;
                case "DEFENSE_TEACHER_POSTPONED" -> "#/defense-teacher/sessions";
                default -> null;
            };
            var read = rs.getTimestamp("read_at");
            return new Notification(rs.getObject("id", UUID.class), kind, rs.getString("title"),
                    rs.getString("summary"), target, path, rs.getTimestamp("occurred_at").toInstant(),
                    read == null ? null : read.toInstant());
        }, userId, size, (long) page * size);
        return new NotificationPage(items,
                jdbc.queryForObject("SELECT count(*) FROM user_notification WHERE recipient_id = ?", Long.class, userId),
                page, size, jdbc.queryForObject("""
                        SELECT count(*) FROM user_notification WHERE recipient_id = ? AND read_at IS NULL
                        """, Long.class, userId));
    }

    @PatchMapping("/{notificationId}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void read(@PathVariable UUID notificationId) {
        if (jdbc.update("""
                UPDATE user_notification SET read_at = coalesce(read_at, clock_timestamp())
                WHERE id = ? AND recipient_id = ?
                """, notificationId, current.get().id()) == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOTIFICATION_NOT_FOUND", "通知不存在或无权访问");
        }
    }

    @PostMapping("/read-all")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void readAll() {
        jdbc.update("""
                UPDATE user_notification SET read_at = clock_timestamp() WHERE recipient_id = ? AND read_at IS NULL
                """, current.get().id());
    }
}
