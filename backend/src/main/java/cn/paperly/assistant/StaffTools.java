package cn.paperly.assistant;

import cn.paperly.defense.DefenseQueries;
import cn.paperly.defense.ProgressCounts;
import cn.paperly.identity.CurrentUser;
import cn.paperly.report.AdvisorTasks;
import cn.paperly.report.revision.RevisionJobs;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import static cn.paperly.assistant.Conversation.Reply;
import static cn.paperly.assistant.StudentTools.TIME;

class StaffTools {
    private final Conversation chat;
    private final CurrentUser current;
    private final JdbcTemplate jdbc;
    private final String question;
    private final String localId;

    StaffTools(Conversation chat, CurrentUser current, JdbcTemplate jdbc, String question, String localId) {
        this.chat = chat;
        this.current = current;
        this.jdbc = jdbc;
        this.question = question;
        this.localId = localId;
    }

    record Student(UUID id, String name, String number) {
        String display() { return name + " · " + number; }
    }

    // Resolve an ordinal only against this conversation. Recheck the current relationship even for a known ID.
    private List<Student> students(String selector, UUID advisor) {
        String key = selector.strip();
        if (localId != null && List.of("学生代号A", "代号A", "A").contains(key)) key = localId;
        UUID id = null;
        if (key.matches("#[1-9][0-9]?")) {
            int position = Integer.parseInt(key.substring(1));
            if (position > chat.students.size()) return List.of();
            id = chat.students.get(position - 1);
        } else if (key.isEmpty() || key.length() > 64 || !question.contains(key)) return List.of();
        return jdbc.query("""
                SELECT p.user_id,u.name,u.login_name FROM student_profile p JOIN app_user u ON p.user_id=u.id
                WHERE (?::uuid IS NULL OR p.advisor_id=?)
                AND (p.user_id=? OR (?::uuid IS NULL AND (u.name=? OR u.login_name=?)))
                ORDER BY u.login_name LIMIT 10
                """, (rs, i) -> new Student(rs.getObject(1,UUID.class), rs.getString(2), rs.getString(3)),
                advisor, advisor, id, id, key, key);
    }

    private Reply choose(List<Student> found, String path) {
        chat.students = found.stream().map(Student::id).toList();
        return new Reply(found.isEmpty() ? "没有匹配的学生或无权访问。请提供完整姓名或学号。" : "有同名学生，请按序号选择。",
                found.stream().map(Student::display).toList(), path, null);
    }

    private static final String SELECTOR = "原话中的完整姓名或学号，列表第N位用#N，例如#2。上次单个学生用#1。无目标填空字符串";

    class Teacher {
        private static final String PATH = "#/advisor/tasks";
        private final AdvisorTasks tasks;
        private final RevisionJobs revisions;

        Teacher(AdvisorTasks tasks, RevisionJobs revisions) {
            this.tasks = tasks;
            this.revisions = revisions;
        }

        @Tool(description = "查询我的待审核报告和待验收任务")
        public Reply pendingReviews() {
            var page = tasks.list(0, 10, "PENDING", null);
            chat.students = page.items().stream().map(AdvisorTasks.Task::studentId).toList();
            return new Reply("共有 " + page.total() + " 项待审核，最多显示最近 10 项。",
                    page.items().stream().map(t -> t.studentName() + " · " + t.studentNumber() + " · 第 "
                            + t.versionNumber() + " 版 · " + TIME.format(t.submittedAt())).toList(), PATH, null);
        }

        @Tool(description = "查看指定指导学生的正式提交历史、版本和审核状态")
        public Reply submissions(@ToolParam(description = SELECTOR) String student) {
            var found = students(student, current.requireRole("TEACHER").id());
            if (found.size() != 1) return choose(found, PATH);
            var s = found.get(0);
            chat.students = List.of(s.id());
            var versions = tasks.list(0, 10, "ALL", s.id());
            return new Reply(s.display() + "，共提交 " + versions.total() + " 版，最多展示最近 10 版。",
                    versions.items().stream().map(t -> "第 " + t.versionNumber() + " 版 · "
                            + StudentTools.reviewLabel(t.status()) + " · " + TIME.format(t.submittedAt())).toList(),
                    "#/advisor/students/" + s.id(), null);
        }

        @Tool(description = "查看指定指导学生待审版本已有的修改意见落实检查，仅查询，不发起生成")
        public Reply revisionStatus(@ToolParam(description = SELECTOR) String student) {
            var teacher = current.requireRole("TEACHER").id();
            var found = students(student, teacher);
            if (found.size() != 1) return choose(found, PATH);
            var s = found.get(0);
            chat.students = List.of(s.id());
            var pending = tasks.list(0, 1, "PENDING", s.id()).items();
            if (pending.isEmpty()) return Reply.note(s.display() + " 当前没有待审核的报告。", PATH);
            var task = pending.get(0);
            var check = revisions.access(task.id(), teacher, false);
            String status = switch (check.status()) {
                case "DISABLED" -> "修改检查未启用";
                case "UNAVAILABLE" -> "暂无可比对的修改意见";
                case "QUEUED", "RUNNING" -> "检查进行中";
                case "SUCCEEDED" -> "检查完成，请结合原文复核";
                case "FAILED", "STALE" -> "检查失败或已过期，可在详情页重试";
                default -> "还没有检查结果，可在详情页发起检查";
            };
            var rows = new ArrayList<String>();
            if ("SUCCEEDED".equals(check.status()) && check.items() != null) {
                for (var item : check.items()) {
                    String result = switch (item.path("status").asText()) {
                        case "IMPLEMENTED" -> "已落实";
                        case "PARTIALLY_IMPLEMENTED" -> "部分落实";
                        case "NOT_IMPLEMENTED" -> "未落实";
                        default -> "证据不足";
                    };
                    rows.add(result + " · " + item.path("requirement").path("text").asText());
                }
            }
            return new Reply(s.display() + " · 第 " + task.versionNumber() + " 版 · " + status,
                    rows, PATH + "/" + task.id(), null);
        }
    }

    class Admin {
        private final DefenseQueries defense;
        private final ProgressCounts counts;
        Admin(DefenseQueries defense, ProgressCounts counts) {
            this.defense = defense;
            this.counts = counts;
        }

        @Tool(description = "统计全校已启用学生的开题进度、各状态人数")
        public Reply overview() {
            current.requireRole("ADMIN");
            var data = counts.students();
            return new Reply("开题进度 · 共 " + data.stream().mapToInt(ProgressCounts.Count::count).sum() + " 名启用学生",
                    data.stream().map(c -> ProgressCounts.label(c.status()) + " · " + c.count() + " 人").toList(),
                    "#/admin/defense", null);
        }

        @Tool(description = "查询待开始的答辩场次容量与剩余名额")
        public Reply capacity() {
            current.requireRole("ADMIN");
            var sessions = defense.sessions().stream().filter(s -> "SCHEDULED".equals(s.state()))
                    .sorted(Comparator.comparing(s -> s.startsAt())).toList();
            return new Reply("待开始 " + sessions.size() + " 场，最多展示最近 10 场。",
                    sessions.stream().limit(10).map(StudentTools::describe).toList(), "#/admin/defense/sessions", null);
        }

        @Tool(description = "查询指定学生当前开题和答辩状态")
        public Reply studentStatus(@ToolParam(description = SELECTOR) String student) {
            current.requireRole("ADMIN");
            var found = students(student, null);
            if (found.size() != 1) return choose(found, "#/home");
            var s = found.get(0);
            chat.students = List.of(s.id());
            return Reply.note(s.display() + " · " + ProgressCounts.label(defense.status(s.id())),
                    "#/admin/students/" + s.id() + "/progress");
        }
    }
}
