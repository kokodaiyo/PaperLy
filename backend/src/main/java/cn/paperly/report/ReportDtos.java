package cn.paperly.report;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class ReportDtos {
    private ReportDtos() {}

    public record Draft(UUID id, long revision, String topic, LocalDate reportDate,
                        List<Plan> plans, Instant updatedAt,
                        List<cn.paperly.documents.ReportData.Course> courses,
                        java.util.Map<String, cn.paperly.files.ReportFiles.FileInfo> sections, boolean editable) {}
    public record RevisionRequest(@NotNull @PositiveOrZero Long expectedRevision) {}
    public record ConfirmCourses(@NotNull UUID previewId, @NotNull @PositiveOrZero Long expectedRevision) {}
    public record SubmitRequest(@NotNull UUID jobId, @NotNull @PositiveOrZero Long expectedRevision) {}
    public record BasicInfoRequest(
            @NotNull(message = "缺少草稿修订号") @PositiveOrZero(message = "修订号不能小于零") Long expectedRevision,
            @NotNull(message = "课题名称不能为 null") @Size(max = 300, message = "课题名称最多 300 字") String topic,
            LocalDate reportDate) {}
    public record PlanRequest(
            @NotNull(message = "缺少草稿修订号") @PositiveOrZero(message = "修订号不能小于零") Long expectedRevision,
            @NotNull(message = "缺少计划列表") @Size(max = 1000, message = "最多保存 1000 项计划") @Valid List<@NotNull(message = "计划行不能为空") Plan> plans) {}
    public record Plan(
            @NotNull(message = "请选择开始日期") LocalDate startDate,
            @NotNull(message = "请选择结束日期") LocalDate endDate,
            @NotBlank(message = "请填写工作内容") @Size(max = 2000, message = "工作内容最多 2000 字") String work,
            @NotBlank(message = "请填写预期成果") @Size(max = 2000, message = "预期成果最多 2000 字") String outcome) {}
}
