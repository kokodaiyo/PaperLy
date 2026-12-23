package cn.paperly.identity;

import cn.paperly.common.ApiError;
import cn.paperly.common.ApiException;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import static cn.paperly.identity.AccountDtos.*;

@Service
public class AccountService {
    private static final RowMapper<UserPrincipal> PRINCIPAL = (rs, n) -> new UserPrincipal(
            rs.getObject("id", UUID.class), rs.getString("login_name"), rs.getString("name"),
            rs.getString("role"), rs.getLong("auth_version"));
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final CurrentUser current;
    private final TransactionTemplate transactions;
    private final String dummyHash;
    public AccountService(JdbcTemplate jdbc, PasswordEncoder passwords, CurrentUser current,
                          PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.current = current;
        this.transactions = new TransactionTemplate(transactionManager);
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
    }

    public UserPrincipal login(LoginRequest request) {
        Credential credential = jdbc.query("""
                SELECT id, login_name, name, role, password_hash, enabled, auth_version
                FROM app_user WHERE login_name = ?
                """, (rs, n) -> new Credential(PRINCIPAL.mapRow(rs, n), rs.getString("password_hash"),
                rs.getBoolean("enabled")), request.loginName().strip()).stream().findFirst().orElse(null);
        String hash = credential == null || credential.hash() == null ? dummyHash : credential.hash();
        // The lookup has returned its connection before BCrypt starts.
        boolean matches = request.password().getBytes(StandardCharsets.UTF_8).length <= 72
                && passwords.matches(request.password(), hash);
        if (!matches || credential == null || !credential.enabled() || credential.hash() == null) {
            throw invalidCredentials();
        }

        return transactions.execute(status -> {
            var checked = credential.user();
            var verified = jdbc.query("""
                    SELECT id, login_name, name, role, auth_version FROM app_user
                    WHERE id = ? AND enabled AND auth_version = ? AND password_hash = ?
                      AND login_name = ? AND role = ?
                    FOR UPDATE
                    """, PRINCIPAL, checked.id(), checked.authVersion(), credential.hash(),
                    checked.loginName(), checked.role()).stream().findFirst().orElseThrow(AccountService::invalidCredentials);
            event(verified.id(), verified.id(), "LOGIN", null, null);
            return verified;
        });
    }

    private static ApiException invalidCredentials() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "学工号或密码错误，或账号已停用");
    }

    public Me me() {
        return me(current.get().id());
    }

    Me me(UUID userId) {
        return jdbc.queryForObject("""
                SELECT u.id, u.login_name, u.name, u.role, p.college, p.major, p.class_name, p.advisor_id,
                       a.name AS supervisor
                FROM app_user u LEFT JOIN student_profile p ON p.user_id = u.id
                LEFT JOIN app_user a ON a.id = p.advisor_id WHERE u.id = ?
                """, (rs, n) -> new Me(rs.getObject("id", UUID.class), rs.getString("login_name"), rs.getString("name"),
                rs.getString("role"), "STUDENT".equals(rs.getString("role")) ? rs.getString("login_name") : null,
                rs.getString("college"), rs.getString("major"), rs.getString("class_name"),
                rs.getObject("advisor_id", UUID.class), rs.getString("supervisor")), userId);
    }

    @Transactional
    public void changePassword(PasswordRequest request) {
        var user = current.get();
        var rows = jdbc.query("SELECT password_hash, auth_version FROM app_user WHERE id = ? FOR UPDATE",
                (rs, n) -> new Object[]{rs.getString(1), rs.getLong(2)}, user.id());
        if (rows.isEmpty() || (long) rows.get(0)[1] != user.authVersion()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "SESSION_EXPIRED", "登录已失效，请重新登录");
        }
        if (request.oldPassword().getBytes(StandardCharsets.UTF_8).length > 72
                || !passwords.matches(request.oldPassword(), (String) rows.get(0)[0])) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "OLD_PASSWORD_INCORRECT", "原密码不正确");
        }
        if (request.newPassword().getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "新密码不能超过 72 字节",
                    List.of(new ApiError.Detail("newPassword", "中文等字符可能占多个字节，请缩短新密码")));
        }
        jdbc.update("UPDATE app_user SET password_hash = ?, auth_version = auth_version + 1 WHERE id = ?",
                passwords.encode(request.newPassword()), user.id());
        event(user.id(), user.id(), "PASSWORD_CHANGED", null, null);
    }

    public void event(UUID actor, UUID target, String action, UUID previousAdvisor, UUID advisor) {
        jdbc.update("""
                INSERT INTO account_event(id, actor_id, target_id, action, previous_advisor_id, advisor_id, trace_id)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), actor, target, action, previousAdvisor, advisor, MDC.get("traceId"));
    }
    private record Credential(UserPrincipal user, String hash, boolean enabled) {}
}
