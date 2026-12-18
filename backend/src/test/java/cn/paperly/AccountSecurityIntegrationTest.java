package cn.paperly;

import cn.paperly.identity.AccountInitializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Testcontainers
class AccountSecurityIntegrationTest {
    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired AccountInitializer initializer;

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
        var result = send(anonymous, post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("loginName", name, "password", password))))
                .andExpect(status().isOk()).andReturn();
        Cookie cookie = result.getResponse().getCookie("PAPERLY_SESSION");
        assertThat(cookie).isNotNull();
        assertThat(cookie.getValue()).isNotEqualTo(anonymous.cookie().getValue());
        return csrf(cookie);
    }
    private void failLogin(String name, String password) throws Exception {
        send(csrf(null), post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("loginName", name, "password", password))))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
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
