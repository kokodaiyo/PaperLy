package cn.paperly;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Testcontainers
@org.springframework.test.annotation.DirtiesContext
class ReportApiIntegrationTest {
    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    private static final String DRAFT = "/api/v1/me/opening-report/draft";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach void clearDrafts() {
        // 测试连接 Testcontainers 独立数据库，不触碰本机开发数据库。
        jdbc.update("DELETE FROM report_draft_plan");
        jdbc.update("DELETE FROM report_draft");
        jdbc.update("DELETE FROM student_report");
    }

    @Test void migrationsAndHealth() throws Exception {
        assertThat(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM flyway_schema_history WHERE success AND version = '10')
                """, Boolean.class)).isTrue();
        perform(get("/api/v1/health")).andExpect(status().isOk()).andExpect(jsonPath("$.database").value("UP"));
        perform(get("/api/v1/me")).andExpect(status().isOk())
                .andExpect(jsonPath("$.studentNumber").value("2026000001"));
    }

    @Test void draftMissingAndCreateIsIdempotent() throws Exception {
        var missing = perform(get(DRAFT)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("DRAFT_NOT_FOUND")).andReturn();
        var body = mapper.readTree(missing.getResponse().getContentAsString());
        assertThat(body.get("traceId").asText()).isEqualTo(missing.getResponse().getHeader("X-Trace-Id"));
        var first = createDraft();
        assertThat(createDraft().get("id")).isEqualTo(first.get("id"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM report_draft", Integer.class)).isEqualTo(1);
    }

    @Test void savesTopicAndPlansAndReadsFromDatabase() throws Exception {
        createDraft();
        perform(patch(DRAFT + "/basic-info").contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRevision\":0,\"topic\":\"  数据持久化验证  \",\"reportDate\":\"2026-12-16\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(1));
        perform(put(DRAFT + "/plan").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("expectedRevision", 1, "plans", List.of(plan("2026-12-16", "2027-01-01"))))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(2));
        perform(get(DRAFT)).andExpect(status().isOk()).andExpect(jsonPath("$.topic").value("数据持久化验证"))
                .andExpect(jsonPath("$.plans[0].work").value("研究与开发"));
        assertThat(jdbc.queryForObject("SELECT topic FROM report_draft", String.class)).isEqualTo("数据持久化验证");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM report_draft_plan", Integer.class)).isEqualTo(1);
    }

    @Test void invalidPlanDoesNotChangePreviousDataOrRevision() throws Exception {
        createDraft();
        perform(put(DRAFT + "/plan").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("expectedRevision", 0, "plans", List.of(plan("2026-12-16", "2026-12-20"))))))
                .andExpect(status().isOk());
        perform(put(DRAFT + "/plan").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("expectedRevision", 1, "plans", List.of(plan("2026-12-20", "2026-12-16"))))))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.details[0].field").value("plans[0].endDate"));
        perform(get(DRAFT)).andExpect(jsonPath("$.revision").value(1))
                .andExpect(jsonPath("$.plans[0].startDate").value("2026-12-16"));
    }

    @Test void malformedAndUnknownFieldsUseUnifiedErrors() throws Exception {
        createDraft();
        perform(patch(DRAFT + "/basic-info").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        perform(patch(DRAFT + "/basic-info").contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRevision\":0,\"topic\":\"课题\",\"studentId\":\"other-student\"}"))
                .andExpect(status().isBadRequest());
        perform(patch(DRAFT + "/basic-info").contentType(MediaType.APPLICATION_JSON).content("{\"topic\":\"课题\"}"))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.details[0].field").value("expectedRevision"));
        perform(get("/api/v1/not-found")).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        perform(put(DRAFT + "/plan").contentType(MediaType.TEXT_PLAIN).content("hello"))
                .andExpect(status().isUnsupportedMediaType()).andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));
    }

    @Test void simultaneousSavesOnlyAllowOneWriter() throws Exception {
        createDraft();
        var gate = new CountDownLatch(1);
        CompletableFuture<Integer> first = CompletableFuture.supplyAsync(() -> saveAtRevisionZero(gate, "第一份"));
        CompletableFuture<Integer> second = CompletableFuture.supplyAsync(() -> saveAtRevisionZero(gate, "第二份"));
        gate.countDown();
        assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(200, 409);
        perform(get(DRAFT)).andExpect(jsonPath("$.revision").value(1));
    }

    @Test void planReplacementAndEmptyDraftWork() throws Exception {
        createDraft();
        perform(put(DRAFT + "/plan").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("expectedRevision", 0, "plans", List.of(plan("2026-12-16", "2026-12-20"))))))
                .andExpect(status().isOk());
        perform(put(DRAFT + "/plan").contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRevision\":1,\"plans\":[]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.plans").isEmpty());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM report_draft_plan", Integer.class)).isZero();
    }

    private org.springframework.test.web.servlet.ResultActions perform(
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
        var principal = new cn.paperly.identity.UserPrincipal(java.util.UUID.fromString("00000000-0000-0000-0000-000000000001"),
                "2026000001", "演示学生", "STUDENT", 0);
        var authentication = org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
                principal, null, java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_STUDENT")));
        return mvc.perform(request.with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication(authentication))
                .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf()));
    }

    private int saveAtRevisionZero(CountDownLatch gate, String topic) {
        try {
            gate.await();
            return perform(patch(DRAFT + "/basic-info").contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsString(Map.of("expectedRevision", 0, "topic", topic))))
                    .andReturn().getResponse().getStatus();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private JsonNode createDraft() throws Exception {
        return mapper.readTree(perform(post(DRAFT)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private Map<String, String> plan(String start, String end) {
        return Map.of("startDate", start, "endDate", end, "work", "研究与开发", "outcome", "原型系统");
    }
}
