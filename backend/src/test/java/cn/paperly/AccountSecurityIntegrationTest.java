package cn.paperly;

import cn.paperly.identity.AccountDtos.LoginRequest;
import cn.paperly.identity.AccountInitializer;
import cn.paperly.identity.AccountService;
import cn.paperly.identity.UserPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "paperly.auth.login-concurrency=2")
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Testcontainers
@org.springframework.test.annotation.DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
class AccountSecurityIntegrationTest {
    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean PasswordEncoder passwords;
    @MockitoSpyBean AccountService accounts;
    @Autowired AccountInitializer initializer;
    @LocalServerPort int port;

    @BeforeEach void clear() {
        jdbc.update("DELETE FROM account_event");
        jdbc.update("DELETE FROM spring_session");
        jdbc.update("DELETE FROM report_draft_plan");
        jdbc.update("DELETE FROM report_draft");
        jdbc.update("DELETE FROM student_report");
        jdbc.update("DELETE FROM student_profile WHERE user_id <> '00000000-0000-0000-0000-000000000001'");
        jdbc.update("DELETE FROM app_user WHERE login_name NOT IN ('admin', '2026000001', 'T-DEMO')");
        jdbc.update("UPDATE app_user SET enabled = true, auth_version = 0, password_hash = CASE WHEN role = 'ADMIN' THEN ? ELSE ? END",
                passwords.encode("123"), passwords.encode("123456"));
    }

    @Test void anonymousAndCsrfFailuresHaveUnifiedErrors() throws Exception {
        var anonymous = mvc.perform(get("/api/v1/me")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED")).andReturn();
        assertThat(json(anonymous).get("traceId").asText()).isEqualTo(anonymous.getResponse().getHeader("X-Trace-Id"));
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"loginName\":\"admin\",\"password\":\"123\"}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        mvc.perform(get("/api/v1/health")).andExpect(status().isOk());
    }

    @Test void defaultAdminUsesDatabaseSessionAndCookie() throws Exception {
        Client admin = login("admin", "123");
        send(admin, get("/api/v1/me")).andExpect(status().isOk()).andExpect(jsonPath("$.role").value("ADMIN"))
                .andExpect(jsonPath("$.password").doesNotExist()).andExpect(jsonPath("$.passwordHash").doesNotExist());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM spring_session WHERE principal_name = 'admin'", Integer.class)).isPositive();
        String hash = jdbc.queryForObject("SELECT password_hash FROM app_user WHERE login_name = 'admin'", String.class);
        assertThat(hash).isNotEqualTo("123");
        assertThat(passwords.matches("123", hash)).isTrue();
    }

    @Test void wrongUnknownAndDisabledCredentialsUseSameError() throws Exception {
        failLogin("admin", "wrong");
        failLogin("unknown", "123456");
        jdbc.update("UPDATE app_user SET enabled = false WHERE login_name = '2026000001'");
        failLogin("2026000001", "123456");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void credentialChangeDuringPasswordCheckRejectsThePendingLogin(boolean resetPassword) throws Exception {
        Client admin = login("admin", "123");
        JsonNode pupil = create(admin, "S901", "学生", "STUDENT");
        String userPath = "/api/v1/admin/users/" + pupil.get("id").asText();
        Client student = login("S901", "123456");
        send(student, patch("/api/v1/me/password").contentType(MediaType.APPLICATION_JSON)
                .content("{\"oldPassword\":\"123456\",\"newPassword\":\"temporary-password\"}"))
                .andExpect(status().isNoContent());

        var checking = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var connectionBound = new AtomicBoolean();
        doAnswer(invocation -> {
            connectionBound.set(TransactionSynchronizationManager.hasResource(jdbc.getDataSource()));
            checking.countDown();
            assertThat(resume.await(15, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(passwords).matches(eq("temporary-password"), anyString());

        Client anonymous = csrf(null);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var attempt = executor.submit(() -> send(anonymous, loginRequest("S901", "temporary-password")).andReturn());
            assertThat(checking.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(connectionBound).isFalse();
            if (resetPassword) {
                send(admin, post(userPath + "/password-reset")).andExpect(status().isNoContent());
            } else {
                for (boolean enabled : new boolean[]{false, true}) {
                    send(admin, patch(userPath + "/status").contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsString(Map.of("enabled", enabled)))).andExpect(status().isOk());
                }
            }
            resume.countDown();
            var result = attempt.get(20, TimeUnit.SECONDS);
            assertThat(result.getResponse().getStatus()).isEqualTo(401);
            assertThat(json(result).get("code").asText()).isEqualTo("INVALID_CREDENTIALS");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM account_event WHERE action = 'LOGIN' AND target_id = ?::uuid",
                    Integer.class, pupil.get("id").asText())).isOne();
            login("S901", resetPassword ? "123456" : "temporary-password");
        } finally {
            resume.countDown();
            executor.shutdownNow();
        }
    }

    @Test void accountDisabledAfterFinalConfirmationCannotUseTheNewSessionForDefense() throws Exception {
        doAnswer(invocation -> {
            var verified = (UserPrincipal) invocation.callRealMethod();
            jdbc.update("UPDATE app_user SET enabled = false, auth_version = auth_version + 1 WHERE id = ?", verified.id());
            return verified;
        }).when(accounts).login(new LoginRequest("2026000001", "123456"));

        var login = send(csrf(null), loginRequest("2026000001", "123456")).andExpect(status().isOk()).andReturn();
        Cookie session = login.getResponse().getCookie("PAPERLY_SESSION");
        assertThat(session).isNotNull();
        mvc.perform(get("/api/v1/me/defense-management").cookie(session)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("SESSION_EXPIRED"));
    }

    @Test void loginConcurrencyLimitReleasesItsSlotAndKeepsExistingSessionsUsable() throws Exception {
        Client existing = login("T-DEMO", "123456");
        Client first = csrf(null);
        Client second = csrf(null);
        Client third = csrf(null);
        var checking = new CountDownLatch(2);
        var resume = new CountDownLatch(1);
        doAnswer(invocation -> {
            checking.countDown();
            assertThat(resume.await(15, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(passwords).matches(eq("123456"), anyString());

        var executor = Executors.newFixedThreadPool(2);
        try {
            var left = executor.submit(() -> send(first, loginRequest("2026000001", "123456")).andReturn());
            var right = executor.submit(() -> send(second, loginRequest("2026000001", "123456")).andReturn());
            assertThat(checking.await(10, TimeUnit.SECONDS)).isTrue();
            send(third, loginRequest("2026000001", "123456")).andExpect(status().isTooManyRequests())
                    .andExpect(header().string("Retry-After", "1")).andExpect(jsonPath("$.code").value("LOGIN_BUSY"));
            send(existing, get("/api/v1/me")).andExpect(status().isOk());
            resume.countDown();
            assertThat(left.get(15, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(200);
            assertThat(right.get(15, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(200);
            send(third, loginRequest("2026000001", "123456")).andExpect(status().isOk());
        } finally {
            resume.countDown();
            executor.shutdownNow();
        }
    }

    @Test void failedSessionWriteReturns503WithoutDeliveringAnAuthenticatedCookie(CapturedOutput output) throws Exception {
        Client anonymous = csrf(null);
        jdbc.execute("""
                CREATE FUNCTION reject_test_login_session() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.attribute_name = 'SPRING_SECURITY_CONTEXT' THEN
                        RAISE EXCEPTION 'test session write failure' USING ERRCODE = '40001';
                    END IF;
                    RETURN NEW;
                END $$
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER reject_test_login_session BEFORE INSERT OR UPDATE ON spring_session_attributes
                    FOR EACH ROW EXECUTE FUNCTION reject_test_login_session()
                    """);
            var result = send(anonymous, loginRequest("2026000001", "123456"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("DATABASE_UNAVAILABLE"))
                    .andExpect(header().doesNotExist("Set-Cookie")).andReturn();
            var traceId = result.getResponse().getHeader("X-Trace-Id");
            assertThat(traceLog(output, traceId)).contains("CREDENTIALS_CONFIRMED", "SESSION_SAVE_FAILED")
                    .doesNotContain("SESSION_RESPONSE_PREPARED", "SESSION_USED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM account_event WHERE action = 'LOGIN' AND trace_id = ?",
                    Integer.class, traceId)).isOne();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM spring_session WHERE principal_name = '2026000001'",
                    Integer.class)).isZero();
            send(anonymous, get("/api/v1/me")).andExpect(status().isUnauthorized());
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS reject_test_login_session ON spring_session_attributes");
            jdbc.execute("DROP FUNCTION reject_test_login_session()");
        }
        send(login("2026000001", "123456"), get("/api/v1/me")).andExpect(status().isOk());
    }

    @Test void lostLoginResponseLeavesNoUsableClientSessionUntilTheStudentRetries(CapturedOutput output) throws Exception {
        Client anonymous = csrf(null);
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).version(HttpClient.Version.HTTP_1_1).build();
        String path = "/api/v1/auth/login";
        var dropped = new AtomicReference<HttpResponse<Void>>();
        var relay = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        relay.createContext(path, exchange -> {
            try (exchange) {
                var upstream = httpLogin(URI.create("http://127.0.0.1:" + port + path), anonymous,
                        exchange.getRequestBody().readAllBytes());
                dropped.set(client.send(upstream, HttpResponse.BodyHandlers.discarding()));
                // Close the downstream exchange without copying any headers or body.
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        });
        relay.start();
        try {
            byte[] body = mapper.writeValueAsBytes(new LoginRequest("2026000001", "123456"));
            URI relayUrl = URI.create("http://127.0.0.1:" + relay.getAddress().getPort() + path);
            assertThatThrownBy(() -> client.send(httpLogin(relayUrl, anonymous, body), HttpResponse.BodyHandlers.discarding()))
                    .isInstanceOf(IOException.class);
        } finally {
            relay.stop(0);
        }

        var completed = dropped.get();
        assertThat(completed).isNotNull();
        assertThat(completed.statusCode()).isEqualTo(200);
        assertThat(completed.headers().firstValue("Set-Cookie")).isPresent();
        String lostTrace = completed.headers().firstValue("X-Trace-Id").orElseThrow();
        assertThat(traceLog(output, lostTrace)).contains("CREDENTIALS_CONFIRMED", "SESSION_RESPONSE_PREPARED")
                .doesNotContain("SESSION_USED", "SESSION_SAVE_FAILED");
        send(anonymous, get("/api/v1/me")).andExpect(status().isUnauthorized());
        send(anonymous, loginRequest("2026000001", "123456")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_INVALID"));

        var retry = send(csrf(anonymous.cookie()), loginRequest("2026000001", "123456")).andExpect(status().isOk()).andReturn();
        Cookie session = retry.getResponse().getCookie("PAPERLY_SESSION");
        assertThat(session).isNotNull();
        mvc.perform(get("/api/v1/me").cookie(session)).andExpect(status().isOk());
        assertThat(traceLog(output, retry.getResponse().getHeader("X-Trace-Id")))
                .contains("CREDENTIALS_CONFIRMED", "SESSION_RESPONSE_PREPARED", "SESSION_USED");
        assertThat(traceLog(output, lostTrace)).doesNotContain("SESSION_USED");
    }

    private static HttpRequest httpLogin(URI uri, Client client, byte[] body) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10))
                .header("Cookie", client.cookie().getName() + "=" + client.cookie().getValue())
                .header("X-CSRF-TOKEN", client.token()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
    }

    private static String traceLog(CapturedOutput output, String traceId) {
        assertThat(traceId).isNotBlank();
        return String.join("\n", output.getAll().lines().filter(line -> line.contains(traceId)).toList());
    }

    @Test void adminCreatesAccountsWithDefaultPasswordAndValidatesProfile() throws Exception {
        Client admin = login("admin", "123");
        JsonNode teacher = create(admin, "T100", "老师甲", "TEACHER");
        JsonNode student = create(admin, "S100", "学生甲", "STUDENT");
        assertThat(student.get("advisorId").isNull()).isTrue();
        login("T100", "123456");
        Client pupil = login("S100", "123456");
        send(pupil, post("/api/v1/me/opening-report/draft")).andExpect(status().isOk());
        send(admin, post("/api/v1/admin/users").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("loginName", "S100", "name", "重复账号", "role", "TEACHER"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOGIN_NAME_EXISTS"));
        send(admin, post("/api/v1/admin/users").contentType(MediaType.APPLICATION_JSON)
                .content("{\"loginName\":\"S_BAD\",\"name\":\"学生\",\"role\":\"STUDENT\"}"))
                .andExpect(status().isUnprocessableEntity());
        send(admin, post("/api/v1/admin/users").contentType(MediaType.APPLICATION_JSON)
                .content("{\"loginName\":\"NEW_ADMIN\",\"name\":\"管理员\",\"role\":\"ADMIN\"}"))
                .andExpect(status().isUnprocessableEntity());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE login_name IN ('S_BAD', 'NEW_ADMIN')", Integer.class)).isZero();
        String hash = jdbc.queryForObject("SELECT password_hash FROM app_user WHERE login_name = 'T100'", String.class);
        assertThat(passwords.matches("123456", hash)).isTrue();
        assertThat(teacher.get("role").asText()).isEqualTo("TEACHER");
    }

    @Test void rolesAndStudentOwnershipAreEnforcedByServer() throws Exception {
        Client admin = login("admin", "123");
        JsonNode student1 = create(admin, "S101", "学生一", "STUDENT");
        create(admin, "S102", "学生二", "STUDENT");
        create(admin, "T101", "老师一", "TEACHER");
        Client first = login("S101", "123456");
        Client second = login("S102", "123456");
        Client teacher = login("T101", "123456");
        send(first, get("/api/v1/admin/users")).andExpect(status().isForbidden());
        send(first, get("/api/v1/advisor/students")).andExpect(status().isForbidden());
        send(teacher, get("/api/v1/admin/users")).andExpect(status().isForbidden());
        send(teacher, get("/api/v1/me/opening-report/draft")).andExpect(status().isForbidden());
        send(admin, get("/api/v1/me/opening-report/draft")).andExpect(status().isForbidden());
        send(first, post("/api/v1/me/opening-report/draft")).andExpect(status().isOk());
        send(first, patch("/api/v1/me/opening-report/draft/basic-info").contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRevision\":0,\"topic\":\"本人草稿\"}"))
                .andExpect(status().isOk());
        send(second, get("/api/v1/me/opening-report/draft")).andExpect(status().isNotFound());
        send(second, get("/api/v1/me?studentId=" + student1.get("id").asText()))
                .andExpect(jsonPath("$.loginName").value("S102"));
        send(second, patch("/api/v1/me/opening-report/draft/basic-info").contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRevision\":1,\"topic\":\"越权修改\",\"studentId\":\"" + student1.get("id").asText() + "\"}"))
                .andExpect(status().isBadRequest());
        send(first, get("/api/v1/me/opening-report/draft")).andExpect(jsonPath("$.topic").value("本人草稿"));
    }

    @Test void advisorScopeChangesImmediatelyForExistingSessions() throws Exception {
        Client admin = login("admin", "123");
        JsonNode first = create(admin, "T201", "导师一", "TEACHER");
        JsonNode second = create(admin, "T202", "导师二", "TEACHER");
        JsonNode pupil1 = create(admin, "S201", "学生一", "STUDENT");
        JsonNode pupil2 = create(admin, "S202", "学生二", "STUDENT");
        assign(admin, pupil1, first);
        assign(admin, pupil2, second);
        Client teacher1 = login("T201", "123456");
        Client teacher2 = login("T202", "123456");
        send(teacher1, get("/api/v1/advisor/students")).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].loginName").value("S201"));
        send(teacher1, get("/api/v1/advisor/students/" + pupil2.get("id").asText())).andExpect(status().isNotFound());
        assign(admin, pupil1, second);
        send(teacher1, get("/api/v1/advisor/students/" + pupil1.get("id").asText())).andExpect(status().isNotFound());
        send(teacher1, get("/api/v1/advisor/students")).andExpect(jsonPath("$.total").value(0));
        send(teacher2, get("/api/v1/advisor/students/" + pupil1.get("id").asText())).andExpect(status().isOk());
        send(teacher2, get("/api/v1/advisor/students")).andExpect(jsonPath("$.total").value(2));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_event WHERE action = 'ADVISOR_ASSIGNED'", Integer.class)).isEqualTo(3);
    }

    @Test void invalidOrDisabledAdvisorDoesNotChangeRelationship() throws Exception {
        Client admin = login("admin", "123");
        JsonNode teacher = create(admin, "T301", "老师", "TEACHER");
        JsonNode pupil = create(admin, "S301", "学生", "STUDENT");
        send(admin, put("/api/v1/admin/students/" + pupil.get("id").asText() + "/advisor").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("advisorId", pupil.get("id").asText())))).andExpect(status().isUnprocessableEntity());
        send(admin, patch("/api/v1/admin/users/" + teacher.get("id").asText() + "/status").contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":false}")).andExpect(status().isOk());
        send(admin, put("/api/v1/admin/students/" + pupil.get("id").asText() + "/advisor").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("advisorId", teacher.get("id").asText())))).andExpect(status().isUnprocessableEntity());
        assertThat(jdbc.queryForObject("SELECT advisor_id FROM student_profile WHERE user_id = ?::uuid", String.class, pupil.get("id").asText())).isNull();
    }

    @Test void passwordChangeRevokesAllSessionsAndStartupDoesNotResetIt() throws Exception {
        Client first = login("admin", "123");
        Client second = login("admin", "123");
        send(first, patch("/api/v1/me/password").contentType(MediaType.APPLICATION_JSON)
                .content("{\"oldPassword\":\"wrong\",\"newPassword\":\"new-password\"}"))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("OLD_PASSWORD_INCORRECT"));
        send(first, get("/api/v1/me")).andExpect(status().isOk());
        send(first, patch("/api/v1/me/password").contentType(MediaType.APPLICATION_JSON)
                .content("{\"oldPassword\":\"123\",\"newPassword\":\"new-password\"}"))
                .andExpect(status().isNoContent());
        send(first, get("/api/v1/me")).andExpect(status().isUnauthorized());
        send(second, get("/api/v1/me")).andExpect(status().isUnauthorized());
        initializer.run(new DefaultApplicationArguments());
        failLogin("admin", "123");
        login("admin", "new-password");
    }

    @Test void disableAndPasswordResetRevokeSessionsAndPreserveData() throws Exception {
        Client admin = login("admin", "123");
        JsonNode pupil = create(admin, "S401", "学生", "STUDENT");
        Client student = login("S401", "123456");
        JsonNode draft = json(send(student, post("/api/v1/me/opening-report/draft")).andExpect(status().isOk()).andReturn());
        String statusPath = "/api/v1/admin/users/" + pupil.get("id").asText() + "/status";
        send(admin, patch(statusPath).contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}")).andExpect(status().isOk());
        send(student, get("/api/v1/me")).andExpect(status().isUnauthorized());
        failLogin("S401", "123456");
        send(admin, patch(statusPath).contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}")).andExpect(status().isOk());
        student = login("S401", "123456");
        send(student, get("/api/v1/me/opening-report/draft")).andExpect(jsonPath("$.id").value(draft.get("id").asText()));
        send(admin, post("/api/v1/admin/users/" + pupil.get("id").asText() + "/password-reset")).andExpect(status().isNoContent());
        send(student, get("/api/v1/me")).andExpect(status().isUnauthorized());
        login("S401", "123456");
    }

    @Test void logoutInvalidatesCurrentCredentialAndPaginationWorks() throws Exception {
        Client admin = login("admin", "123");
        send(admin, get("/api/v1/admin/users?role=STUDENT&q=2026&page=0&size=1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].loginName").value("2026000001"));
        send(admin, get("/api/v1/admin/users?size=0")).andExpect(status().isBadRequest());
        send(admin, post("/api/v1/auth/logout")).andExpect(status().isNoContent());
        send(admin, get("/api/v1/me")).andExpect(status().isUnauthorized());
    }

    private Client csrf(Cookie cookie) throws Exception {
        var request = get("/api/v1/auth/csrf");
        if (cookie != null) request.cookie(cookie);
        var result = mvc.perform(request).andExpect(status().isOk()).andReturn();
        Cookie next = result.getResponse().getCookie("PAPERLY_SESSION");
        if (next != null) {
            assertThat(next.isHttpOnly()).isTrue();
            assertThat(result.getResponse().getHeaders("Set-Cookie").toString()).contains("SameSite=Lax");
        }
        return new Client(next == null ? cookie : next, json(result).get("token").asText());
    }
    private Client login(String name, String password) throws Exception {
        Client anonymous = csrf(null);
        var result = send(anonymous, loginRequest(name, password)).andExpect(status().isOk()).andReturn();
        Cookie cookie = result.getResponse().getCookie("PAPERLY_SESSION");
        assertThat(cookie).isNotNull();
        assertThat(cookie.getValue()).isNotEqualTo(anonymous.cookie().getValue());
        return csrf(cookie);
    }
    private void failLogin(String name, String password) throws Exception {
        send(csrf(null), loginRequest(name, password))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }
    private MockHttpServletRequestBuilder loginRequest(String name, String password) throws Exception {
        return post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("loginName", name, "password", password)));
    }
    private JsonNode create(Client admin, String login, String name, String role) throws Exception {
        return json(send(admin, post("/api/v1/admin/users").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("loginName", login, "name", name, "role", role,
                        "college", "计算机学院", "major", "软件工程", "className", "一班"))))
                .andExpect(status().isCreated()).andReturn());
    }
    private void assign(Client admin, JsonNode pupil, JsonNode teacher) throws Exception {
        send(admin, put("/api/v1/admin/students/" + pupil.get("id").asText() + "/advisor").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("advisorId", teacher.get("id").asText())))).andExpect(status().isOk());
    }
    private org.springframework.test.web.servlet.ResultActions send(Client client, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.cookie(client.cookie()).header("X-CSRF-TOKEN", client.token()));
    }
    private JsonNode json(MvcResult result) throws Exception { return mapper.readTree(result.getResponse().getContentAsString()); }
    private record Client(Cookie cookie, String token) {}
}
