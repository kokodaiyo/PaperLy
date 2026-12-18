package cn.paperly.identity;

import cn.paperly.common.ApiError;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class AccountImportDtos {
    private AccountImportDtos() {}
    public record ImportRow(int rowNumber, String role, String loginName, String name, String college,
                            String major, String className, List<ApiError.Detail> errors) {
        public AccountDtos.CreateUserRequest request() {
            return new AccountDtos.CreateUserRequest(loginName, name, role, college, major, className);
        }
    }
    public record Preview(UUID previewId, String fileName, int totalRows, int errorRows,
                          boolean canConfirm, Instant expiresAt, List<ImportRow> rows) {}
    public record ConfirmRequest(@NotNull(message = "缺少导入预览编号") UUID previewId) {}
    public record Receipt(UUID previewId, int importedCount, Instant confirmedAt) {}
}
