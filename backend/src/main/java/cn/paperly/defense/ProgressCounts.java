package cn.paperly.defense;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class ProgressCounts {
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
    private final JdbcTemplate jdbc;

    ProgressCounts(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Count(String status, int count) {}

    public List<Count> students() {
        return jdbc.query("SELECT status, count(*) FROM defense_student_progress WHERE enabled GROUP BY status ORDER BY status",
                (rs, row) -> new Count(rs.getString(1), rs.getInt(2)));
    }

    public static String label(String status) {
        return STATUS_LABELS.getOrDefault(status, status);
    }
}
