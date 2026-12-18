package cn.paperly.identity;

import jakarta.validation.constraints.*;
import java.util.List;
import java.util.UUID;

public final class AccountDtos {
    private AccountDtos() {}
    public record LoginRequest(@NotBlank(message = "请输入学工号") @Size(max = 32, message = "学工号最多 32 字") String loginName,
                               @NotBlank(message = "请输入密码") @Size(max = 72, message = "密码过长") String password) {}
    public record PasswordRequest(@NotBlank(message = "请输入原密码") @Size(max = 72, message = "密码过长") String oldPassword,
                                  @NotBlank(message = "请输入新密码") @Size(min = 6, max = 72, message = "新密码至少 6 个字符，且不超过 72 字节") String newPassword) {}
    public record Me(UUID id, String loginName, String name, String role, String studentNumber,
                     String college, String major, String className, UUID advisorId, String supervisor) {}
    public record CreateUserRequest(
            @NotBlank(message = "请输入学工号") @Size(max = 32, message = "学工号最多 32 字") String loginName,
            @NotBlank(message = "请输入姓名") @Size(max = 100, message = "姓名最多 100 字") String name,
            @NotNull(message = "请选择身份") @Pattern(regexp = "STUDENT|TEACHER", message = "只能创建学生或老师") String role,
            @Size(max = 100, message = "学院最多 100 字") String college,
            @Size(max = 100, message = "专业最多 100 字") String major,
            @Size(max = 100, message = "班级最多 100 字") String className) {}
    public record User(UUID id, String loginName, String name, String role, boolean enabled,
                       String college, String major, String className, UUID advisorId, String supervisor) {}
    public record Page<T>(List<T> items, long total, int page, int size) {}
    public record AdvisorRequest(@NotNull(message = "请选择指导老师") UUID advisorId) {}
    public record StatusRequest(@NotNull(message = "请指定启用状态") Boolean enabled) {}
}
