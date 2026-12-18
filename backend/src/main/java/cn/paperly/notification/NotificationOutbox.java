package cn.paperly.notification;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Component
public class NotificationOutbox {
    private final JdbcTemplate jdbc;

    public NotificationOutbox(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void defense(UUID eventId, UUID recipient, String kind, String title, String summary, UUID target) {
        jdbc.update("""
                INSERT INTO notification_outbox(event_key, recipient_id, kind, title, summary, target_id)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (event_key) DO NOTHING
                """, kind + ":" + eventId + ":" + recipient, recipient, kind, title, summary, target);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void reportPending(UUID studentId) {
        jdbc.update("""
                INSERT INTO notification_outbox(event_key, recipient_id, kind, title, summary, target_id)
                SELECT 'REPORT_SUBMITTED:' || v.id || ':' || p.advisor_id, p.advisor_id, 'REPORT_SUBMITTED',
                       '开题报告待审核', u.name || '提交了第 ' || v.number || ' 版开题报告。', v.id
                FROM report_version v JOIN student_report r ON r.id = v.report_id
                JOIN student_profile p ON p.user_id = r.student_id JOIN app_user u ON u.id = p.user_id
                WHERE r.student_id = ? AND v.lifecycle = 'OPEN' AND p.advisor_id IS NOT NULL
                ON CONFLICT (event_key) DO NOTHING
                """, studentId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void reportReviewed(UUID versionId, UUID studentId, String decision, int number) {
        String result = "APPROVED".equals(decision) ? "通过" : "待修改";
        jdbc.update("""
                INSERT INTO notification_outbox(event_key, recipient_id, kind, title, summary, target_id)
                VALUES (?, ?, 'REPORT_REVIEWED', ?, ?, ?) ON CONFLICT (event_key) DO NOTHING
                """, "REPORT_REVIEWED:" + versionId + ":" + studentId, studentId, "开题报告已有审核结论",
                "第 " + number + " 版开题报告的审核结论为“" + result + "”。", versionId);
    }
}
