package cn.paperly.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.UUID;
import cn.paperly.identity.LoginTrace;
import cn.paperly.identity.SecurityErrorWriter;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestLoggingFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(RequestLoggingFilter.class);
    private final SecurityErrorWriter errors;
    private final String sessionCookieName;
    public RequestLoggingFilter(SecurityErrorWriter errors, @Value("${server.servlet.session.cookie.name:SESSION}") String sessionCookieName) {
        this.errors = errors;
        this.sessionCookieName = sessionCookieName;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String traceId = UUID.randomUUID().toString();
        long start = System.nanoTime();
        request.setAttribute("traceId", traceId);
        response.setHeader("X-Trace-Id", traceId);
        response.setHeader("Cache-Control", "no-store");
        MDC.put("traceId", traceId);
        try {
            chain.doFilter(request, response);
        } catch (DataAccessException | TransactionException e) {
            LoginTrace.persistenceFailed(request);
            log.error("Request persistence unavailable", e);
            if (response.isCommitted()) throw e;
            response.resetBuffer();
            errors.write(request, response, 503, "DATABASE_UNAVAILABLE", "数据服务暂时不可用，请稍后重试");
        } finally {
            LoginTrace.responseFinished(request, response, sessionCookieName);
            log.atInfo().addKeyValue("method", request.getMethod())
                    .addKeyValue("path", request.getRequestURI())
                    .addKeyValue("status", response.getStatus())
                    .addKeyValue("durationMs", (System.nanoTime() - start) / 1_000_000)
                    .log("HTTP request completed");
            MDC.remove("traceId");
        }
    }
}
