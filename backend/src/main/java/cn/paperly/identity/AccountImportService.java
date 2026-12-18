package cn.paperly.identity;

import cn.paperly.common.ApiError;
import cn.paperly.common.ApiException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import java.time.Instant;
import java.util.*;
import static cn.paperly.identity.AccountImportDtos.*;

@Service
public class AccountImportService {
    private final JdbcTemplate jdbc;
    private final CurrentUser current;
    private final AccountExcel excel;
    private final ObjectMapper mapper;
    private final AdminService admin;
    private final int ttlMinutes;

    public AccountImportService(JdbcTemplate jdbc, CurrentUser current, AccountExcel excel, ObjectMapper mapper,
                                AdminService admin, @Value("${paperly.account-import.preview-ttl-minutes:30}") int ttlMinutes) {
        this.jdbc = jdbc; this.current = current; this.excel = excel; this.mapper = mapper; this.admin = admin; this.ttlMinutes = ttlMinutes;
    }

    @Transactional
    public Preview preview(MultipartFile file) {
        var actor = current.requireRole("ADMIN");
        List<ImportRow> rows = excel.read(file);
        var occurrences = new HashMap<String, Integer>();
        for (ImportRow row : rows) if (!row.loginName().isBlank()) occurrences.merge(row.loginName(), 1, Integer::sum);
        Set<String> existing = existing(occurrences.keySet());
        for (ImportRow row : rows) {
            if (occurrences.getOrDefault(row.loginName(), 0) > 1) row.errors().add(new ApiError.Detail("loginName", "该学工号在此文件中重复"));
            if (existing.contains(row.loginName())) row.errors().add(new ApiError.Detail("loginName", "该学工号在系统中已存在，不会覆盖原账号"));
        }
        int errorRows = (int) rows.stream().filter(row -> !row.errors().isEmpty()).count();
        String fileName = cleanFileName(file.getOriginalFilename());
        if (errorRows > 0) return new Preview(null, fileName, rows.size(), errorRows, false, null, rows);
        UUID id = UUID.randomUUID();
        Instant expiresAt = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP + (? * INTERVAL '1 minute')", (rs, n) -> rs.getTimestamp(1).toInstant(), ttlMinutes);
        jdbc.update("""
                INSERT INTO account_import_preview(id, created_by, file_name, rows_json, row_count, expires_at)
                VALUES (?, ?, ?, ?::jsonb, ?, ?)
                """, id, actor.id(), fileName, write(rows), rows.size(), java.sql.Timestamp.from(expiresAt));
        return new Preview(id, fileName, rows.size(), 0, true, expiresAt, rows);
    }

    @Transactional
    public Receipt confirm(UUID previewId) {
        var actor = current.requireRole("ADMIN");
        var previews = jdbc.query("""
                SELECT rows_json::text, row_count, confirmed_at, expires_at <= CURRENT_TIMESTAMP AS expired
                FROM account_import_preview WHERE id = ? AND created_by = ? FOR UPDATE
                """, (rs, n) -> new SavedPreview(rs.getString(1), rs.getInt(2),
                rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toInstant(), rs.getBoolean(4)), previewId, actor.id());
        if (previews.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "IMPORT_PREVIEW_NOT_FOUND", "导入预览不存在或当前无权访问，请重新上传");
        var saved = previews.get(0);
        // 已确认的预览始终返回原结果，网络重试或并发确认不会重复创建账号。
        if (saved.confirmedAt() != null) return new Receipt(previewId, saved.count(), saved.confirmedAt());
        if (saved.expired()) throw new ApiException(HttpStatus.CONFLICT, "IMPORT_PREVIEW_EXPIRED", "导入预览已过期，请重新上传并检查");
        List<ImportRow> rows = read(saved.json());
        Set<String> existing = existing(rows.stream().map(ImportRow::loginName).toList());
        var conflicts = rows.stream().filter(row -> existing.contains(row.loginName()))
                .map(row -> new ApiError.Detail("rows[" + row.rowNumber() + "].loginName", "第 " + row.rowNumber() + " 行学工号已存在，请重新上传检查")).toList();
        if (!conflicts.isEmpty()) throw new ApiException(HttpStatus.CONFLICT, "IMPORT_CONFLICT", "预览后账号发生变化，本批没有导入，请重新上传", conflicts);
        for (ImportRow row : rows) {
            try { admin.create(row.request()); }
            catch (ApiException e) {
                if ("LOGIN_NAME_EXISTS".equals(e.code())) throw new ApiException(HttpStatus.CONFLICT, "IMPORT_CONFLICT",
                        "导入时发现学工号冲突，本批没有导入，请重新上传",
                        List.of(new ApiError.Detail("rows[" + row.rowNumber() + "].loginName", "第 " + row.rowNumber() + " 行学工号刚被创建")));
                throw e;
            }
        }
        Instant confirmed = jdbc.queryForObject("UPDATE account_import_preview SET confirmed_at = clock_timestamp() WHERE id = ? RETURNING confirmed_at",
                (rs, n) -> rs.getTimestamp(1).toInstant(), previewId);
        return new Receipt(previewId, saved.count(), confirmed);
    }

    private Set<String> existing(Collection<String> names) {
        if (names.isEmpty()) return Set.of();
        String placeholders = String.join(",", Collections.nCopies(names.size(), "?"));
        return new HashSet<>(jdbc.query("SELECT login_name FROM app_user WHERE login_name IN (" + placeholders + ")",
                (rs, n) -> rs.getString(1), names.toArray()));
    }
    private String write(List<ImportRow> rows) {
        try { return mapper.writeValueAsString(rows); }
        catch (java.io.IOException e) { throw new IllegalStateException("Cannot encode import preview", e); }
    }
    private List<ImportRow> read(String json) {
        try { return mapper.readValue(json, new TypeReference<>() {}); }
        catch (java.io.IOException e) { throw new IllegalStateException("Cannot read import preview", e); }
    }
    private String cleanFileName(String name) {
        if (name == null) return "账号.xlsx";
        String clean = name.replace('\\', '/'); clean = clean.substring(clean.lastIndexOf('/') + 1);
        return clean.length() > 255 ? clean.substring(clean.length() - 255) : clean;
    }
    private record SavedPreview(String json, int count, Instant confirmedAt, boolean expired) {}
}
