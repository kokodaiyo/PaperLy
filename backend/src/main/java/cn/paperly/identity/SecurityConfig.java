package cn.paperly.identity;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;

@Configuration
public class SecurityConfig {
    @Bean PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(); }
    @Bean HttpSessionSecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }
    @Bean HttpSessionCsrfTokenRepository csrfTokenRepository() { return new HttpSessionCsrfTokenRepository(); }

    @Bean @org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
    SecurityFilterChain security(HttpSecurity http, JdbcTemplate jdbc, SecurityErrorWriter errors,
                                      HttpSessionSecurityContextRepository contexts,
                                      HttpSessionCsrfTokenRepository csrfTokens) throws Exception {
        http.headers(headers -> headers.frameOptions(frame -> frame.sameOrigin()))
                .securityContext(context -> context.securityContextRepository(contexts))
                .requestCache(cache -> cache.disable())
                .formLogin(form -> form.disable()).httpBasic(basic -> basic.disable())
                .csrf(csrf -> csrf.csrfTokenRepository(csrfTokens)
                        .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/v1/health", "/api/v1/auth/csrf", "/api/v1/auth/login").permitAll()
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .requestMatchers("/api/v1/advisor/**").hasRole("TEACHER")
                        .requestMatchers("/api/v1/defense-teacher/**").hasRole("TEACHER")
                        .requestMatchers("/api/v1/me/defense-management", "/api/v1/me/defense-rounds",
                                "/api/v1/me/defense-assignments/**").hasRole("STUDENT")
                        .requestMatchers("/api/v1/me/opening-report/**").hasRole("STUDENT")
                        .anyRequest().authenticated())
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, exception) -> errors.write(request, response, 401,
                                "UNAUTHENTICATED", "请先登录"))
                        .accessDeniedHandler((request, response, exception) -> errors.write(request, response, 403,
                                exception instanceof CsrfException ? "CSRF_INVALID" : "FORBIDDEN",
                                exception instanceof CsrfException ? "页面安全凭据已失效，请重试" : "没有此操作权限")))
                .logout(logout -> logout.logoutUrl("/api/v1/auth/logout").deleteCookies("PAPERLY_SESSION")
                        .logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)))
                .addFilterAfter(new AccountStatusFilter(jdbc, errors), SecurityContextHolderFilter.class);
        return http.build();
    }
}
