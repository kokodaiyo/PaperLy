package cn.paperly.assistant;

import cn.paperly.defense.DefenseQueries;
import cn.paperly.defense.ProgressCounts;
import cn.paperly.identity.CurrentUser;
import cn.paperly.report.AdvisorTasks;
import cn.paperly.report.ReportPreparation;
import cn.paperly.report.revision.RevisionJobs;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
record AssistantTools(CurrentUser current, DefenseQueries defense, ReportPreparation reports, AdvisorTasks tasks,
                      RevisionJobs revisions, ProgressCounts counts, JdbcTemplate jdbc) {
    Object forUser(Conversation chat, String question, String localId) {
        var staff = new StaffTools(chat, current, jdbc, question, localId);
        return switch (current.get().role()) {
            case "STUDENT" -> new StudentTools(chat, current, reports, defense);
            case "TEACHER" -> staff.new Teacher(tasks, revisions);
            case "ADMIN" -> staff.new Admin(defense, counts);
            default -> throw new IllegalStateException("Unknown role");
        };
    }

    record LocalRead(String tool, Conversation.Reply reply) {}

    // Match only complete, unambiguous read requests. Never guess a student, ordinal or write intent.
    LocalRead readOnlyFallback(String question, Object available) {
        String text = question.replaceFirst("[？?。！!]+$", "").strip();
        if (available instanceof StudentTools student) {
            return switch (text) {
                case "我的审核进度和导师意见", "审核进度", "导师意见", "我的审核进度" ->
                        new LocalRead("myReview", student.myReview());
                case "有哪些场次可以预约", "有哪些可预约场次", "可预约场次", "我的答辩安排" ->
                        new LocalRead("mySessions", student.mySessions());
                default -> null;
            };
        }
        if (available instanceof StaffTools.Teacher teacher &&
                ("有哪些报告等我审核".equals(text) || "待审核报告".equals(text)))
            return new LocalRead("pendingReviews", teacher.pendingReviews());
        if (available instanceof StaffTools.Admin admin) {
            return switch (text) {
                case "全校开题进度如何", "全校开题进度" -> new LocalRead("overview", admin.overview());
                case "各场答辩还有多少名额", "场次容量" -> new LocalRead("capacity", admin.capacity());
                default -> null;
            };
        }
        return null;
    }
}
