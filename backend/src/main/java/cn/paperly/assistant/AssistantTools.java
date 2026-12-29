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
}
