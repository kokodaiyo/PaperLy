package cn.paperly.identity;

import cn.paperly.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import static cn.paperly.identity.AccountDtos.*;

@RestController
@RequestMapping("/api/v1")
public class AuthController {
    private final AccountService accounts;
    private final HttpSessionSecurityContextRepository contexts;
    private final HttpSessionCsrfTokenRepository csrfTokens;
    private final Semaphore loginSlots;
    public AuthController(AccountService accounts, HttpSessionSecurityContextRepository contexts, HttpSessionCsrfTokenRepository csrfTokens,
                          @Value("${paperly.auth.login-concurrency:0}") int loginConcurrency) {
        this.accounts = accounts; this.contexts = contexts; this.csrfTokens = csrfTokens;
        if (loginConcurrency < 0) throw new IllegalArgumentException("Login concurrency must be nonnegative");
        loginSlots = loginConcurrency == 0 ? null : new Semaphore(loginConcurrency);
    }

    @GetMapping("/auth/csrf")
    public Map<String, String> csrf(CsrfToken token) { return Map.of("token", token.getToken(), "headerName", token.getHeaderName()); }

    @PostMapping("/auth/login")
    public Me login(@Valid @RequestBody LoginRequest body, HttpServletRequest request, HttpServletResponse response) {
        if (loginSlots != null && !loginSlots.tryAcquire()) {
            response.setHeader("Retry-After", "1");
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "LOGIN_BUSY", "当前登录请求较多，请稍后重试");
        }
        UserPrincipal user;
        try {
            user = accounts.login(body);
        } finally {
            if (loginSlots != null) loginSlots.release();
        }
        LoginTrace.credentialsConfirmed(request);
        var profile = accounts.me(user.id());
        // 防止会话固定攻击，并更换登录前的 CSRF token。
        if (request.getSession(false) != null) request.changeSessionId();
        else request.getSession(true);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(user, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + user.role()))));
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
        csrfTokens.saveToken(null, request, response);
        LoginTrace.sessionPrepared(request);
        return profile;
    }

    @GetMapping("/me") public Me me() { return accounts.me(); }

    @PatchMapping("/me/password") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void password(@Valid @RequestBody PasswordRequest body, HttpServletRequest request) {
        accounts.changePassword(body);
        if (request.getSession(false) != null) request.getSession(false).invalidate();
        SecurityContextHolder.clearContext();
    }
}
