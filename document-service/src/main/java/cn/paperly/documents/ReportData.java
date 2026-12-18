package cn.paperly.documents;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/** Values must come from the same immutable draft revision as the five files. */
public record ReportData(String draftRevision, BasicInfo basicInfo, LocalDate reportDate,
                         List<Course> courses, List<Plan> plans, Map<String, String> sections) {
    public static final List<String> SECTION_KEYS = List.of("rationale", "objectives", "design", "features", "conditions");
    public record BasicInfo(String name, String studentNumber, String college, String major,
                            String className, String topic, String supervisor) { }
    public record Course(String name, BigDecimal credits, String grade) { }
    public record Plan(LocalDate startDate, LocalDate endDate, String work, String outcome) { }

    public void validate() {
        required(draftRevision, "草稿修订号");
        if (basicInfo == null || reportDate == null) invalid("基本信息和报告日期不能为空");
        for (String s : List.of(value(basicInfo.name()), value(basicInfo.studentNumber()),
                value(basicInfo.college()), value(basicInfo.major()), value(basicInfo.className()),
                value(basicInfo.topic()), value(basicInfo.supervisor()))) required(s, "报告基本信息");
        if (courses == null || courses.isEmpty()) invalid("请先导入课程");
        Map<String, List<Boolean>> grades = new HashMap<>();
        for (Course c : courses) {
            if (c == null) invalid("课程行不能为空");
            required(c.name(), "课程名称"); required(c.grade(), "课程成绩");
            if (c.credits() == null || c.credits().signum() <= 0 ||
                    c.credits().remainder(new BigDecimal("0.5")).signum() != 0)
                invalid("课程学分须为大于 0 的 0.5 的整数倍");
            grades.computeIfAbsent(c.name().strip(), k -> new ArrayList<>()).add(passes(c.grade().strip()));
        }
        for (var e : grades.entrySet()) if (e.getValue().size() > 1 &&
                e.getValue().stream().filter(Boolean::booleanValue).count() != 1)
            invalid("同名课程的重修记录必须恰好有一条及格：" + e.getKey());
        if (plans == null || plans.isEmpty()) invalid("请至少填写一行工作计划");
        for (Plan p : plans) {
            if (p == null || p.startDate() == null || p.endDate() == null) invalid("计划起止日期不能为空");
            if (p.startDate().isAfter(p.endDate())) invalid("计划开始日期不能晚于结束日期");
            required(p.work(), "计划工作内容"); required(p.outcome(), "计划预期成果");
        }
        if (sections == null || !sections.keySet().equals(new HashSet<>(SECTION_KEYS)))
            invalid("必须提供且仅提供 rationale、objectives、design、features、conditions 五部分 Word");
        sections.values().forEach(s -> required(s, "章节文件路径"));
    }
    public static boolean passes(String s) {
        try {
            BigDecimal n = new BigDecimal(s);
            if (n.signum() < 0 || n.compareTo(new BigDecimal("100")) > 0) invalid("数字成绩须在 0–100 之间");
            return n.compareTo(new BigDecimal("60")) >= 0;
        } catch (NumberFormatException e) {
            if (Set.of("优秀", "良好", "中等", "及格", "合格", "通过").contains(s)) return true;
            if (Set.of("不及格", "不合格", "未通过").contains(s)) return false;
            invalid("无法识别的课程成绩：" + s); return false;
        }
    }
    private static String value(String s) { return s == null ? "" : s; }
    private static void required(String s, String name) {
        if (s == null || s.isBlank()) invalid(name + "不能为空");
        if (s != null && s.length() > 10000) invalid(name + "过长");
    }
    private static void invalid(String message) { throw new DocumentException("INVALID_REPORT", message); }
}
