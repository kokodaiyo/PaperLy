package cn.paperly.assistant;

import cn.paperly.defense.DefenseDtos.Session;
import cn.paperly.defense.DefenseQueries;
import cn.paperly.defense.ProgressCounts;
import cn.paperly.defense.StudentBookings.Preview;
import cn.paperly.identity.CurrentUser;
import cn.paperly.report.ReportPreparation;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

import static cn.paperly.assistant.Conversation.*;

class StudentTools {
    private static final String PATH = "#/defense";
    static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Shanghai"));
    private final Conversation chat;
    private final CurrentUser current;
    private final ReportPreparation reports;
    private final DefenseQueries defense;

    StudentTools(Conversation chat, CurrentUser current, ReportPreparation reports, DefenseQueries defense) {
        this.chat = chat;
        this.current = current;
        this.reports = reports;
        this.defense = defense;
    }

    private UUID student() { return current.requireRole("STUDENT").id(); }

    @Tool(description = "查看我本人的开题进度、审核状态和最近一次导师意见")
    public Reply myReview() {
        var status = ProgressCounts.label(defense.status(student()));
        var overview = reports.overview();
        var review = overview.latestReviewedVersion();
        String detail = review == null ? "尚无导师审核记录。" :
                "最近一次审核 · 第 " + review.number() + " 版 · " + reviewLabel(review.status()) + "\n"
                        + (review.reviewComment() == null ? "未填写意见" : review.reviewComment());
        return new Reply("开题进度 · " + status, List.of("当前报告 · " + reviewLabel(overview.status()), detail),
                "#/opening-report", null);
    }

    static String reviewLabel(String status) {
        return switch (status) {
            case "APPROVED" -> "审核通过";
            case "WITHDRAWN" -> "已撤回";
            case "DRAFT" -> "草稿";
            case "NOT_STARTED" -> "尚未创建";
            default -> ProgressCounts.label(status);
        };
    }

    static String describe(Session s) {
        return TIME.format(s.startsAt()) + " · " + s.groupName() + " · " + s.location()
                + " · 剩余 " + (s.capacity() - s.assignedCount()) + "/" + s.capacity() + " 个名额";
    }

    @Tool(description = "查看我的答辩安排、预约资格、可预约的场次和剩余名额。未明确选择场次时先调用此工具")
    public Reply mySessions() {
        var data = defense.management(student());
        chat.sessions = List.of();
        var a = data.assignment();
        if (a != null) {
            var s = a.session();
            return Reply.note(ProgressCounts.label(data.eligibility()) + " · " + TIME.format(s.startsAt()) + " · "
                    + s.groupName() + " · " + s.location() + (a.canCancel() ? "，可以自助取消。" : "，不能自助取消。"), PATH);
        }
        if (!"ELIGIBLE".equals(data.eligibility()))
            return Reply.note("当前状态为“" + ProgressCounts.label(data.eligibility()) + "”，暂不能自助预约。", PATH);
        var available = data.sessions().stream().filter(s -> s.assignedCount() < s.capacity()).toList();
        var visible = available.stream().limit(10).toList();
        chat.sessions = visible.stream().map(Session::id).toList();
        return new Reply(visible.isEmpty() ? "当前没有可预约的场次。" :
                "可预约 " + available.size() + " 场，按时间显示前 " + visible.size() + " 场。请按序号选择。",
                visible.stream().map(StudentTools::describe).toList(), PATH, null);
    }

    @Tool(description = "用户明确要预约列表中的某一场时生成预约确认卡。不能执行预约")
    public Reply prepareBooking(@ToolParam(description = "用户指定的列表序号，从1开始。没指定填0") int index) {
        if (index < 1 || index > chat.sessions.size()) return mySessions();
        var target = chat.sessions.get(index - 1);
        var selected = defense.management(student()).sessions().stream()
                .filter(s -> s.id().equals(target) && s.assignedCount() < s.capacity()).findFirst();
        if (selected.isEmpty()) return Reply.note("这场已不可约，请重新查询场次。", PATH);
        var s = selected.get();
        chat.preview = new Preview(s.id(), s.groupName(), s.startsAt(), s.endsAt(), s.location(), null);
        return card(chat.preview);
    }

    @Tool(description = "用户明确要取消自己现有的答辩预约时生成取消确认卡。不能执行取消")
    public Reply prepareCancellation() {
        var a = defense.management(student()).assignment();
        if (a == null) return Reply.note("当前没有答辩预约。", PATH);
        if (!a.canCancel()) return Reply.note("不足 72 小时或非首次答辩不能自助取消，请联系管理员。", PATH);
        var s = a.session();
        chat.preview = new Preview(s.id(), s.groupName(), s.startsAt(), s.endsAt(), s.location(), a.id());
        return card(chat.preview);
    }

    private Reply card(Preview p) {
        boolean book = p.assignment() == null;
        return new Reply(book ? "确认预约这场答辩？名额以确认时为准。" : "确认取消预约？名额将立即释放。",
                List.of(TIME.format(p.start()) + " 至 " + TIME.format(p.end()), p.group() + " · " + p.location()),
                PATH, new Action(UUID.randomUUID(), book ? "BOOK" : "CANCEL"));
    }
}
