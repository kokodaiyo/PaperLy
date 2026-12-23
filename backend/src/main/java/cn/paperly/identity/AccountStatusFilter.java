package cn.paperly.identity;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;

/** 每次请求重新校验停用状态及凭据版本，避免旧会话继续生效。 */
class AccountStatusFilter extends OncePerRequestFilter {
    private final JdbcTemplate jdbc;
    private final SecurityErrorWriter errors;
    AccountStatusFilter(JdbcTemplate jdbc, SecurityErrorWriter errors) { this.jdbc = jdbc; this.errors = errors; }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof UserPrincipal user) {
            try {
                boolean valid = Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM app_user WHERE id = ? AND enabled = true
                          AND auth_version = ? AND role = ?)
                        """, Boolean.class, user.id(), user.authVersion(), user.role()));
                if (!valid) {
                    var session = request.getSession(false);
                    if (session != null) session.invalidate();
                    SecurityContextHolder.clearContext();
                    errors.write(request, response, 401, "SESSION_EXPIRED", "登录已失效，请重新登录");
                    return;
                }
                LoginTrace.sessionUsed(request);
            } catch (DataAccessException e) {
                LoggerFactory.getLogger(getClass()).error("Account status check unavailable", e);
                errors.write(request, response, 503, "DATABASE_UNAVAILABLE", "数据服务暂时不可用，请稍后重试");
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
