package cn.paperly.defense;

import cn.paperly.PaperlyApplication;
import cn.paperly.files.ReportFiles;
import cn.paperly.identity.UserPrincipal;
import com.sun.net.httpserver.HttpServer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes = {PaperlyApplication.class, DefenseBookingIntegrationTest.TimeConfig.class},
        properties = {"paperly.defense.poll-ms=3600000", "paperly.summary.enabled=true"})
@AutoConfigureMockMvc
@Testcontainers
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class DefenseBookingIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    @Container static final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    private static final Instant EXACT = Instant.parse("2035-01-02T01:00:00Z");
    private static final Instant START = EXACT.plus(Duration.ofHours(72));
    private static final String ADMIN_GROUPS = "/api/v1/admin/defense-groups";
    private static final String ADMIN_SESSIONS = "/api/v1/admin/defense-sessions";
    private static final String ADMIN_ASSIGNMENTS = "/api/v1/admin/defense-assignments";
    private static final String BOOKINGS = "/api/v1/me/defense-assignments";

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @TestConfiguration
    static class TimeConfig {
        @Bean AtomicReference<Instant> time() { return new AtomicReference<>(EXACT); }
        @Bean @Primary Clock testClock(AtomicReference<Instant> time) {
            return new Clock() {
                public ZoneId getZone() { return ZoneOffset.UTC; }
                public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
                public Instant instant() { return time.get(); }
            };
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired StringRedisTemplate redisClient;
    @Autowired PlatformTransactionManager transactions;
    @Autowired DefenseLifecycle lifecycle;
    @Autowired ReportFiles files;
    @Autowired AtomicReference<Instant> time;
    @Value("${paperly.defense.rate-limit.total}") String totalBookingLimit;
    UserPrincipal admin;
    UserPrincipal teacher;
    UUID group;
    UUID session;

    @BeforeEach
    void setup() throws Exception {
        time.set(EXACT);
        jdbc.execute("TRUNCATE defense_session, defense_group, defense_schedule_event, notification_outbox, user_notification CASCADE");
        var keys = redisClient.keys("paperly:{defense-book}:*");
        if (keys != null && !keys.isEmpty()) redisClient.delete(keys);
        admin = user("ADMIN");
        teacher = user("TEACHER");
        group = id(call(admin, post(ADMIN_GROUPS), Map.of("name", "答辩一组", "leaderId", teacher.id(),
                "memberIds", List.of(teacher.id()))).andExpect(status().isCreated()));
        session = createSession("2035-01-05");
    }

    @Test
    void exact72HoursAllowsBookingAndCancellationButOneMillisecondLessRequiresAdmin() throws Exception {
        var student = approvedStudent();
        call(student, get("/api/v1/me/defense-management"), null)
                .andExpect(jsonPath("$.eligibility").value("ELIGIBLE")).andExpect(jsonPath("$.sessions[0].id").value(session.toString()));
        var first = id(book(student, session).andExpect(status().isCreated()));
        assertThat(id(book(student, session).andExpect(status().isCreated()))).isEqualTo(first);
        call(student, delete(BOOKINGS + "/" + first), null).andExpect(status().isNoContent());
        var second = id(book(student, session).andExpect(status().isCreated()));
        assertThat(second).isNotEqualTo(first);
        time.set(EXACT.plusMillis(1));
        call(student, delete(BOOKINGS + "/" + second), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEFENSE_NOTICE_REQUIRED"));
        book(approvedStudent(), session).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DEFENSE_NOTICE_REQUIRED"));
        call(admin, delete(ADMIN_ASSIGNMENTS + "/" + second), Map.of("reason", "调整时间")).andExpect(status().isNoContent());
        assertThat(count(session)).isZero();
    }

    @Test
    void bookingKeyRecoversLostResponseWithoutRebookingAfterCancellation() throws Exception {
        var student = approvedStudent();
        var key = UUID.randomUUID();
        var pool = Executors.newFixedThreadPool(2);
        UUID first;
        try {
            var go = new CountDownLatch(1);
            Callable<UUID> attempt = () -> {
                go.await();
                return id(book(student, session, key).andExpect(status().isCreated()));
            };
            var left = pool.submit(attempt);
            var right = pool.submit(attempt);
            go.countDown();
            first = left.get(30, TimeUnit.SECONDS);
            assertThat(right.get(30, TimeUnit.SECONDS)).isEqualTo(first);
        } finally { pool.shutdownNow(); }
        assertThat(count(session)).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM notification_outbox WHERE recipient_id = ? AND kind = 'DEFENSE_STUDENT_ASSIGNMENT'
                """, Integer.class, student.id())).isOne();

        var other = createSession("2035-01-06");
        book(student, other, key).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEFENSE_BOOKING_KEY_REUSED"));
        call(student, delete(BOOKINGS + "/" + first), null).andExpect(status().isNoContent());
        assertThat(id(book(student, session, key).andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("CANCELLED")))).isEqualTo(first);
        assertThat(count(session)).isZero();
        assertThat(id(book(student, session, UUID.randomUUID()).andExpect(status().isCreated()))).isNotEqualTo(first);
        assertThat(count(session)).isOne();
    }

    @Test
    void bookingKeysAreScopedToStudentAndReplayAfterBookingWindowCloses() throws Exception {
        var key = UUID.randomUUID();
        var student = approvedStudent();
        call(student, post(BOOKINGS).header("Idempotency-Key", "short"), Map.of("sessionId", session))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DEFENSE_INVALID_BOOKING_KEY"));
        var first = id(book(student, session, key).andExpect(status().isCreated()));
        assertThat(id(book(approvedStudent(), session, key).andExpect(status().isCreated()))).isNotEqualTo(first);
        book(student, session, UUID.randomUUID()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEFENSE_ALREADY_ASSIGNED"));
        time.set(START.plusSeconds(1));
        assertThat(id(book(student, session, key).andExpect(status().isCreated()))).isEqualTo(first);
    }

    @Test
    void concurrentBookingAndAdminAssignmentNeverExceedNineAndCancellationReleasesOneSeat() throws Exception {
        var observer = approvedStudent();
        var emptySession = createSession("2035-01-06");
        var students = new ArrayList<UserPrincipal>();
        for (int i = 0; i < 24; i++) students.add(approvedStudent());
        var pool = Executors.newFixedThreadPool(24);
        try {
            var go = new CountDownLatch(1);
            var attempts = new ArrayList<Future<Integer>>();
            for (int i = 0; i < students.size(); i++) {
                var student = students.get(i);
                boolean delegated = i % 3 == 0;
                attempts.add(pool.submit(() -> {
                    go.await();
                    return (delegated ? assign(student, session) : book(student, session)).andReturn().getResponse().getStatus();
                }));
            }
            go.countDown();
            var results = new ArrayList<Integer>();
            for (var attempt : attempts) results.add(attempt.get(30, TimeUnit.SECONDS));
            assertThat(results).containsOnly(201, 409);
            assertThat(results.stream().filter(result -> result == 201)).hasSize(9);
        } finally { pool.shutdownNow(); }
        assertThat(count(session)).isEqualTo(9);
        call(observer, get("/api/v1/me/defense-management"), null).andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentLength())
                        .isEqualTo(result.getResponse().getContentAsByteArray().length))
                .andExpect(jsonPath("$.sessions[0].id").value(session.toString()))
                .andExpect(jsonPath("$.sessions[0].assignedCount").value(9))
                .andExpect(jsonPath("$.sessions[1].id").value(emptySession.toString()))
                .andExpect(jsonPath("$.sessions[1].assignedCount").value(0));
        var one = jdbc.queryForObject("SELECT id FROM defense_session_assignment WHERE session_id = ? AND state = 'ACTIVE' LIMIT 1",
                UUID.class, session);
        call(admin, delete(ADMIN_ASSIGNMENTS + "/" + one), Map.of("reason", "释放名额")).andExpect(status().isNoContent());
        call(observer, get("/api/v1/me/defense-management"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.sessions[0].assignedCount").value(8));
        book(observer, session).andExpect(status().isCreated());
        assertThat(count(session)).isEqualTo(9);
    }

    @Test
    void realRedisLimitsRepeatedBookingAndApprovalUsesLatestNonWithdrawnVersion() throws Exception {
        var student = approvedStudent();
        version(student, 2, false);
        for (int i = 0; i < 5; i++) {
            book(student, session).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DEFENSE_REPORT_NOT_APPROVED"));
        }
        book(student, session).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("DEFENSE_RATE_LIMITED"));
        String limitKey = "paperly:{defense-book}:student:" + student.id();
        assertThat(redisClient.getExpire(limitKey)).isPositive();
        assertThat(count(session)).isZero();
        redisClient.opsForValue().set("paperly:{defense-book}:total", totalBookingLimit, Duration.ofSeconds(10));
        book(approvedStudent(), session).andExpect(status().isTooManyRequests());
        assertThat(count(session)).isZero();
    }

    @Test
    void fixtureSupportsGroupChangesSingleStudentMovesAndInPlacePostponement() throws Exception {
        var newLeader = user("TEACHER");
        var groupPath = ADMIN_GROUPS + "/" + group;
        call(admin, put(groupPath), Map.of("name", "答辩一组", "leaderId", newLeader.id(),
                "memberIds", List.of(newLeader.id()), "reason", "原老师时间冲突")).andExpect(status().isOk());
        call(teacher, get("/api/v1/defense-teacher/sessions/" + session), null).andExpect(status().isNotFound());
        call(newLeader, get("/api/v1/defense-teacher/sessions/" + session), null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.teachers[0].leader").value(true));
        var student = approvedStudent();
        var id = id(book(student, session).andExpect(status().isCreated()));
        var other = createSession("2035-01-06");
        book(student, other).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DEFENSE_ALREADY_ASSIGNED"));
        call(admin, put(ADMIN_ASSIGNMENTS + "/" + id), Map.of("sessionId", other, "reason", "时间冲突"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replacesId").value(id.toString()));
        call(admin, put(ADMIN_SESSIONS + "/" + other), Map.of("groupId", group, "date", "2035-01-06", "period", "MORNING",
                "location", "A202", "bookingOpensAt", EXACT.minusSeconds(600), "bookingClosesAt", EXACT.plusSeconds(600),
                "reason", "换教室")).andExpect(status().isOk()).andExpect(jsonPath("$.location").value("A202"));
        call(admin, post(ADMIN_SESSIONS + "/" + other + "/postpone"), Map.of("reason", "教室停用", "schedule", Map.of(
                "groupId", group, "date", "2035-01-07", "period", "AFTERNOON", "location", "B202",
                "bookingOpensAt", EXACT.minusSeconds(600), "bookingClosesAt", EXACT.plusSeconds(600))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(other.toString()));
        call(student, get("/api/v1/me/defense-management"), null)
                .andExpect(jsonPath("$.assignment.session.location").value("B202"));
        assertThat(count(session)).isZero();
        assertThat(count(other)).isOne();
        call(admin, get("/api/v1/admin/overview"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.students[?(@.status == 'BOOKED')].count").value(org.hamcrest.Matchers.hasItem(1)));
        call(admin, get("/api/v1/admin/students/" + student.id() + "/progress"), null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.defense.status").value("BOOKED"));
        call(admin, get("/api/v1/admin/exports/assignments"), null).andExpect(status().isOk())
                .andExpect(content().contentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
    }

    @Test
    void unsuccessfulBulkMoveKeepsOriginalAssignmentsAndLaterMoveIsAtomic() throws Exception {
        var original = approvedStudent();
        var target = createSession("2035-01-06");
        var first = id(assign(original, session).andExpect(status().isCreated()));
        var second = id(assign(approvedStudent(), session).andExpect(status().isCreated()));
        UUID last = null;
        for (int i = 0; i < 8; i++) last = id(assign(approvedStudent(), target).andExpect(status().isCreated()));
        var request = Map.of("targetSessionId", target, "reason", "校内活动导致场地冲突");
        call(admin, post(ADMIN_SESSIONS + "/" + session + "/postpone"), request).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEFENSE_SESSION_FULL"));
        assertThat(count(session)).isEqualTo(2);
        assertThat(count(target)).isEqualTo(8);
        call(admin, delete(ADMIN_ASSIGNMENTS + "/" + last), Map.of("reason", "改排")).andExpect(status().isNoContent());
        call(admin, post(ADMIN_SESSIONS + "/" + session + "/postpone"), request).andExpect(status().isOk());
        assertThat(count(session)).isZero();
        assertThat(count(target)).isEqualTo(9);
        assertThat(jdbc.queryForList("SELECT replaces_id FROM defense_session_assignment WHERE replaces_id IS NOT NULL", UUID.class))
                .containsExactlyInAnyOrder(first, second);
        call(teacher, get("/api/v1/defense-teacher/sessions/" + session), null).andExpect(status().isNotFound());
    }

    @Test
    void assignedTeacherSeesOnlyApprovedVersionAndStartLocksItWhenNewVersionIsPending() throws Exception {
        var student = approvedStudent();
        var original = jdbc.queryForObject("SELECT current_defense_version_id FROM student_report WHERE student_id = ?", UUID.class, student.id());
        var intruder = user("TEACHER");
        var assignment = id(book(student, session).andExpect(status().isCreated()));
        var pending = version(student, 2, false);
        var teacherPath = "/api/v1/defense-teacher/sessions/" + session;
        call(intruder, get(teacherPath), null).andExpect(status().isNotFound());
        call(student, get(teacherPath), null).andExpect(status().isForbidden());
        call(approvedStudent(), delete(BOOKINGS + "/" + assignment), null).andExpect(status().isNotFound());
        call(teacher, get(teacherPath), null).andExpect(jsonPath("$.students[0].reportVersionId").value(original.toString()));
        var approvedFile = jdbc.queryForObject("SELECT pdf_file_id FROM report_version WHERE id = ?", UUID.class, original);
        var pendingFile = jdbc.queryForObject("SELECT pdf_file_id FROM report_version WHERE id = ?", UUID.class, pending);
        call(teacher, get("/api/v1/files/" + approvedFile), null).andExpect(status().isOk());
        call(teacher, get("/api/v1/files/" + pendingFile), null).andExpect(status().isNotFound());
        time.set(START);
        var worker = new TransactionTemplate(transactions);
        worker.executeWithoutResult(tx -> lifecycle.advance(session));
        worker.executeWithoutResult(tx -> lifecycle.advance(session));
        assertThat(jdbc.queryForObject("SELECT locked_report_version_id FROM defense_round WHERE assignment_id = ?",
                UUID.class, assignment)).isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM defense_round_teacher WHERE round_id = ?", Integer.class, assignment)).isOne();
        time.set(START.plus(Duration.ofHours(3)));
        worker.executeWithoutResult(tx -> lifecycle.advance(session));
        call(student, get("/api/v1/me/defense-rounds"), null)
                .andExpect(jsonPath("$[0].state").value("AWAITING_RESULT"));
    }

    @Test
    void summaryUsesLockedWordAndRetriesInAnIndependentWorker() throws Exception {
        var student = approvedStudent();
        var round = id(assign(student, session).andExpect(status().isCreated()));
        advance(session, START);
        UUID locked = jdbc.queryForObject("SELECT locked_report_version_id FROM defense_round WHERE id = ?",
                UUID.class, round);
        var word = files.save(Path.of(System.getProperty("paperly.report.initial-template")),
                student.id(), "DOCX", "synthetic-school-template.docx");
        jdbc.update("UPDATE report_version SET word_file_id = ? WHERE id = ?", word.id(), locked);
        UUID newer = version(student, 2, true);
        String path = "/api/v1/defense-teacher/rounds/" + round;
        String summary = path + "/report-summary";
        call(teacher, get(summary), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NOT_REQUESTED"));
        call(student, post(summary), null).andExpect(status().isForbidden());
        call(user("TEACHER"), get(summary), null).andExpect(status().isNotFound());
        call(user("TEACHER"), post(summary), null).andExpect(status().isNotFound());
        call(teacher, post(summary), null).andExpect(status().isAccepted());
        call(teacher, post(summary), null).andExpect(status().isAccepted());
        assertThat(jdbc.queryForList("SELECT report_version_id FROM defense_report_summary", UUID.class))
                .containsExactly(locked).doesNotContain(newer);

        HttpServer gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger modelCalls = new AtomicInteger();
        AtomicReference<JsonNode> request = new AtomicReference<>();
        gateway.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var payload = json.readTree(exchange.getRequestBody());
                request.set(payload);
                int callNumber = modelCalls.incrementAndGet();
                JsonNode input = json.readTree(payload.path("messages").get(1).path("content").asText());
                String content;
                if (input.has("claims")) {
                    var verdicts = new ArrayList<Map<String, String>>();
                    for (JsonNode claim : input.path("claims")) {
                        verdicts.add(Map.of("id", claim.path("id").asText(), "verdict", "SUPPORTED"));
                    }
                    content = json.writeValueAsString(Map.of("verdicts", verdicts));
                } else if (input.has("evidence")) {
                    if (callNumber == 2) {
                        try { Thread.sleep(3200); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
                    }
                    var evidence = input.path("evidence");
                    content = json.writeValueAsString(Map.of("claims", List.of(
                            mockClaim("C1", "problem", "报告拟对现有研究场景中的需求和技术现状进行分析，以明确需要解决的研究问题。", evidence.get(0)),
                            mockClaim("C2", "plannedFunctions", "拟搭建原型框架，围绕文档列出的关键问题设计解决方法并开展可行性验证。", evidence.get(1)),
                            mockClaim("C3", "technicalApproach", "计划比较经验先验和强化学习反馈的对比设置，并分析不同实验组的结果。", evidence.get(2)),
                            mockClaim("C4", "expectedOutcome", "预期按工作计划逐步开展验证并得到用于分析的实验结果。", evidence.get(3)))));
                } else {
                    var categories = Map.of("1", "problem", "2", "coreFunctions", "3", "technicalApproach", "6", "expectedOutcome");
                    var groups = new ArrayList<Map<String, Object>>();
                    var used = new java.util.HashSet<String>();
                    for (JsonNode paragraph : input.path("paragraphs")) {
                        String section = paragraph.path("sectionId").asText();
                        if (categories.containsKey(section) && used.add(section)) {
                            assertThat(paragraph.path("text").asText()).isNotBlank();
                            groups.add(Map.of("category", categories.get(section), "anchorId", paragraph.path("id").asText(),
                                    "contextIds", List.of(), "relevance", 3, "specificity", 2, "context", 2));
                        }
                    }
                    content = json.writeValueAsString(Map.of("groups", groups));
                }
                byte[] response = json.writeValueAsBytes(Map.of(
                        "id", "summary-integration", "model", "deepseek-v4.1-flash-1214",
                        "choices", List.of(Map.of("index", 0, "finish_reason", "stop",
                                "message", Map.of("role", "assistant", "content", content))),
                        "usage", Map.of("prompt_tokens", 100, "completion_tokens", 50, "total_tokens", 150)));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        gateway.start();
        try (var rabbit = new GenericContainer<>("rabbitmq:4.1-management-alpine").withExposedPorts(5672)
                .withEnv("RABBITMQ_DEFAULT_USER", "summary_test").withEnv("RABBITMQ_DEFAULT_PASS", "summary_test")) {
            rabbit.start();
            try (var worker = new SpringApplicationBuilder(PaperlyApplication.class).run(
                    "--spring.main.web-application-type=none", "--spring.profiles.active=local",
                    "--spring.datasource.url=" + postgres.getJdbcUrl(),
                    "--spring.datasource.username=" + postgres.getUsername(),
                    "--spring.datasource.password=" + postgres.getPassword(),
                    "--spring.rabbitmq.host=" + rabbit.getHost(), "--spring.rabbitmq.port=" + rabbit.getMappedPort(5672),
                    "--spring.rabbitmq.username=summary_test", "--spring.rabbitmq.password=summary_test",
                    "--paperly.summary.worker-enabled=true", "--paperly.summary.timeout-seconds=2",
                    "--paperly.summary.base-url=http://127.0.0.1:" + gateway.getAddress().getPort() + "/v1",
                    "--paperly.summary.api-key=mock-key", "--paperly.summary.dispatch-ms=100")) {
                UUID pdf = jdbc.queryForObject("SELECT pdf_file_id FROM report_version WHERE id = ?", UUID.class, locked);
                call(teacher, get("/api/v1/files/" + pdf), null).andExpect(status().isOk());
                call(teacher, put(path + "/my-score"), Map.of("score", 70, "comment", "仍可评分")).andExpect(status().isOk());
                var failed = awaitSummary(summary, "FAILED");
                assertThat(failed.path("errorCode").asText()).isEqualTo("MODEL_TIMEOUT");
                assertThat(failed.path("excerpts").size()).isEqualTo(4);
                assertThat(failed.path("items").isEmpty()).isTrue();
                call(teacher, post(summary), null).andExpect(status().isAccepted());
                var result = awaitSummary(summary, "SUCCEEDED");
                assertThat(result.path("items").size()).isEqualTo(4);
                assertThat(result.path("excerpts").size()).isEqualTo(4);
                assertThat(result.path("items").get(2).path("sections").get(0).asText()).isEqualTo("三、研究方案设计及可行性分析");
                call(teacher, post(summary), null).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCEEDED"));
                assertThat(modelCalls.get()).isEqualTo(4);
                assertThat(request.get().path("model").asText()).isEqualTo("deepseek-v4.1-flash-1214");
                String payload = request.get().path("messages").get(1).path("content").asText();
                assertThat(payload).contains("强化学习反馈").doesNotContain("2025111111", "有效沟通技巧", "小红");
                assertThat(jdbc.queryForObject("SELECT sum(prompt_tokens) FROM defense_report_summary_attempt", Integer.class)).isEqualTo(300);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM defense_report_summary_use WHERE first_served_at IS NOT NULL",
                        Integer.class)).isOne();
            }
        } finally {
            gateway.stop(0);
        }
    }

    private static Map<String, Object> mockClaim(String id, String key, String text, JsonNode excerpt) {
        return Map.of("id", id, "key", key, "text", text,
                "evidenceIds", List.of(excerpt.path("passages").get(0).path("paragraphId").asText()));
    }

    private JsonNode awaitSummary(String path, String status) throws Exception {
        Instant deadline = Instant.now().plusSeconds(25);
        JsonNode result;
        do {
            result = json.readTree(call(teacher, get(path), null).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            if (status.equals(result.path("status").asText())) return result;
            Thread.sleep(150);
        } while (Instant.now().isBefore(deadline));
        throw new AssertionError("Expected summary status " + status + ", last response: " + result);
    }

    @Test
    void scoresStayPrivateUntilSubmittedAndPublicationRequiresEndAndAllScores() throws Exception {
        var reviewer = user("TEACHER");
        var third = user("TEACHER");
        call(admin, put(ADMIN_GROUPS + "/" + group), Map.of("name", "答辩一组", "leaderId", teacher.id(),
                "memberIds", List.of(teacher.id(), reviewer.id(), third.id()), "reason", "新增评委"))
                .andExpect(status().isOk());
        var student = approvedStudent();
        var round = id(assign(student, session).andExpect(status().isCreated()));
        advance(session, START);
        String path = "/api/v1/defense-teacher/rounds/" + round;
        call(user("TEACHER"), get(path), null).andExpect(status().isNotFound());
        call(student, get(path), null).andExpect(status().isForbidden());
        call(reviewer, put(path + "/my-score"), Map.of("score", 59, "comment", "仅本人可见的草稿"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("DRAFT"));
        call(teacher, get(path), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewers[?(@.teacherId == '" + reviewer.id() + "')].score").value(org.hamcrest.Matchers.hasItem((Object) null)));
        call(reviewer, post(path + "/my-score/submit"), Map.of("score", 59.5, "comment", "小数分"))
                .andExpect(status().isUnprocessableEntity());
        UUID score = id(submitScore(reviewer, round, 59).andExpect(status().isOk()));
        submitScore(teacher, round, 60).andExpect(status().isOk());
        call(reviewer, get(path), null).andExpect(status().isOk()).andExpect(jsonPath("$.reviewers").isEmpty());
        call(reviewer, post(path + "/scores/" + score + "/return"), Map.of("reason", "复核"))
                .andExpect(status().isForbidden());
        call(reviewer, put(path + "/my-score"), Map.of("score", 70, "comment", "尝试覆盖"))
                .andExpect(status().isConflict());
        publish(round, "PASS").andExpect(status().isConflict());
        advance(session, START.plus(Duration.ofHours(3)));
        publish(round, "PASS").andExpect(status().isConflict());
        call(teacher, post(path + "/scores/" + score + "/return"), Map.of("reason", "补充说明"))
                .andExpect(status().isOk());
        submitScore(third, round, 60).andExpect(status().isOk());
        call(reviewer, get(path), null).andExpect(jsonPath("$.myScore.returnReason").value("补充说明"));
        submitScore(reviewer, round, 59).andExpect(status().isOk());
        call(student, get("/api/v1/me/defense-rounds"), null).andExpect(jsonPath("$[0].result").doesNotExist());
        publish(round, "PASS").andExpect(status().isOk()).andExpect(jsonPath("$.round.result.finalScore").value(60));
        assertProgress(student, "COMPLETED");
        call(reviewer, get(path), null).andExpect(jsonPath("$.round.result").doesNotExist());
        call(student, get("/api/v1/me/defense-rounds"), null)
                .andExpect(jsonPath("$[0].result.teacherOpinions.length()").value(3))
                .andExpect(jsonPath("$[0].result.teacherOpinions[0].score").doesNotExist());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_outbox WHERE target_id = ? AND kind = 'DEFENSE_RESULT_READY'",
                Integer.class, round)).isOne();
    }

    @Test
    void revisionAcceptanceCompletesAndCorrectionSupersedesOnlyTheEffectiveResult() throws Exception {
        var student = approvedStudent();
        var advisor = user("TEACHER");
        prepareRevisionDraft(student, advisor);
        call(admin, get("/api/v1/admin/advisor-assignments").param("assigned", "true").param("q", student.loginName()), null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].advisorId").value(advisor.id().toString()));
        var round = id(assign(student, session).andExpect(status().isCreated()));
        advance(session, START.plus(Duration.ofHours(3)));
        submitScore(teacher, round, 75).andExpect(status().isOk());
        publish(round, "PASS_WITH_REVISION").andExpect(status().isOk());
        assertProgress(student, "REVISION_REQUIRED");
        var revision = submitRevision(student, "第一次修改");
        String path = "/api/v1/advisor/tasks/" + revision;
        call(advisor, get(path), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewType").value("POST_DEFENSE"))
                .andExpect(jsonPath("$.defenseResult.teacherOpinions[0].score").doesNotExist())
                .andExpect(jsonPath("$.version.sourceDefenseRoundId").value(round.toString()));
        decide(advisor, revision, "CHANGES_REQUESTED").andExpect(status().isOk());
        assertProgress(student, "REVISION_REQUIRED");
        var second = submitRevision(student, "第二次修改");
        assertProgress(student, "AWAITING_REVISION_REVIEW");
        String correct = "/api/v1/admin/defense-rounds/" + round + "/correction";
        call(admin, post(correct), Map.of("reason", "复核答辩意见")).andExpect(status().isOk());
        assertProgress(student, "CORRECTING");
        call(student, get("/api/v1/me/defense-rounds"), null).andExpect(jsonPath("$[0].result").doesNotExist());
        decide(advisor, second, "APPROVED").andExpect(status().isConflict());
        call(student, post("/api/v1/me/opening-report/versions/" + second + "/withdraw"), null).andExpect(status().isConflict());
        call(student, patch("/api/v1/me/opening-report/draft/basic-info"), Map.of(
                "expectedRevision", 2, "topic", "更正期间禁止修改", "reportDate", "2035-01-05")).andExpect(status().isConflict());
        String teacherPath = "/api/v1/defense-teacher/rounds/" + round;
        var score = json.readTree(call(teacher, get(teacherPath), null).andReturn().getResponse().getContentAsString())
                .path("myScore").path("id").asText();
        call(teacher, post(teacherPath + "/scores/" + score + "/return"), Map.of("reason", "核对原始分数"))
                .andExpect(status().isOk());
        submitScore(teacher, round, 82).andExpect(status().isOk());
        publish(round, "PASS_WITH_REVISION").andExpect(status().isOk())
                .andExpect(jsonPath("$.round.result.revision").value(2)).andExpect(jsonPath("$.round.result.finalScore").value(82));
        assertThat(jdbc.queryForList("""
                SELECT final_score FROM defense_result_publication WHERE round_id = ? ORDER BY revision
                """, Integer.class, round)).containsExactly(75, 82);
        call(advisor, get("/api/v1/advisor/tasks/" + second), null).andExpect(jsonPath("$.canDecide").value(false));
        assertProgress(student, "REVISION_REQUIRED");
        var updated = submitRevision(student, "根据更正意见修改");
        decide(advisor, updated, "APPROVED").andExpect(status().isOk());
        assertProgress(student, "COMPLETED");
        call(student, get("/api/v1/me/opening-report/overview"), null)
                .andExpect(jsonPath("$.progress").value("COMPLETED")).andExpect(jsonPath("$.editable").value(false));
    }

    @Test
    void failedRoundRequiresApprovedRevisionAndFollowUpLocksItsOwnReport() throws Exception {
        var student = approvedStudent();
        var advisor = user("TEACHER");
        prepareRevisionDraft(student, advisor);
        var nextSession = createSession("2035-01-06");
        var round = id(assign(student, session).andExpect(status().isCreated()));
        advance(session, START.plus(Duration.ofHours(3)));
        submitScore(teacher, round, 59).andExpect(status().isOk());
        publish(round, "PASS").andExpect(status().isUnprocessableEntity());
        publish(round, "FAIL").andExpect(status().isOk());
        assign(student, nextSession).andExpect(status().isConflict());
        var revision = submitRevision(student, "补充研究方案");
        assertProgress(student, "AWAITING_FOLLOWUP_REVIEW");
        assign(student, nextSession).andExpect(status().isConflict());
        decide(advisor, revision, "APPROVED").andExpect(status().isOk()).andExpect(jsonPath("$.reviewType").value("PRE_DEFENSE"));
        assertProgress(student, "AWAITING_FOLLOWUP_ASSIGNMENT");
        call(admin, get("/api/v1/admin/users").param("role", "STUDENT").param("progress", "AWAITING_FOLLOWUP_ASSIGNMENT"), null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(student.id().toString()));
        var next = id(assign(student, nextSession).andExpect(status().isCreated()).andExpect(jsonPath("$.roundNumber").value(2)));
        call(student, delete(BOOKINGS + "/" + next), null).andExpect(status().isConflict());
        advance(nextSession, START.plus(Duration.ofDays(1)).plus(Duration.ofHours(3)));
        call(teacher, get("/api/v1/defense-teacher/rounds/" + next), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.reportVersionId").value(revision.toString())).andExpect(jsonPath("$.myScore").doesNotExist());
        submitScore(teacher, next, 87).andExpect(status().isOk());
        publish(next, "PASS").andExpect(status().isOk());
        assertProgress(student, "COMPLETED");
        call(student, get("/api/v1/me/defense-rounds"), null)
                .andExpect(jsonPath("$[0].result.finalScore").value(87)).andExpect(jsonPath("$[1].result.finalScore").value(59));
        call(admin, post("/api/v1/admin/defense-rounds/" + round + "/correction"), Map.of("reason", "更正首轮意见"))
                .andExpect(status().isOk());
        assertProgress(student, "CORRECTING");
        call(admin, post("/api/v1/admin/defense-rounds/" + next + "/correction"), Map.of("reason", "同时更正另一轮"))
                .andExpect(status().isConflict());
        publish(round, "FAIL").andExpect(status().isOk()).andExpect(jsonPath("$.round.result.revision").value(2));
        assertProgress(student, "COMPLETED");
        call(admin, get("/api/v1/admin/students/" + student.id() + "/progress"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.correctionHistory[0].previousPublications[0].finalScore").value(59));
    }

    @Test
    void cancelledRoundCanBeRearrangedWithoutConsumingTheRoundNumber() throws Exception {
        var student = approvedStudent();
        var nextSession = createSession("2035-01-10");
        jdbc.update("UPDATE defense_session SET booking_closes_at = ? WHERE id = ?",
                DefenseQueries.at(START.plus(Duration.ofHours(1))), nextSession);
        var round = id(assign(student, session).andExpect(status().isCreated()));
        advance(session, START);
        call(admin, delete(ADMIN_ASSIGNMENTS + "/" + round), Map.of("reason", "学生需要改期"))
                .andExpect(status().isNoContent());
        assertProgress(student, "AWAITING_REASSIGNMENT");
        call(student, get("/api/v1/me/defense-rounds"), null)
                .andExpect(jsonPath("$[0].state").value("CANCELLED"))
                .andExpect(jsonPath("$[0].result").doesNotExist());
        book(student, nextSession).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEFENSE_ADMIN_ASSIGNMENT"));
        var replacement = id(assign(student, nextSession).andExpect(status().isCreated())
                .andExpect(jsonPath("$.roundNumber").value(1)));
        advance(nextSession, START.plus(Duration.ofDays(5)).plus(Duration.ofHours(3)));
        call(teacher, get("/api/v1/defense-teacher/rounds/" + replacement), null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.round.number").value(1));
    }

    private void advance(UUID sessionId, Instant now) {
        time.set(now);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> lifecycle.advance(sessionId));
    }

    private ResultActions submitScore(UserPrincipal reviewer, UUID round, int score) throws Exception {
        return call(reviewer, post("/api/v1/defense-teacher/rounds/" + round + "/my-score/submit"),
                Map.of("score", score, "comment", "根据汇报内容评定"));
    }

    private ResultActions publish(UUID round, String outcome) throws Exception {
        return call(teacher, post("/api/v1/defense-teacher/rounds/" + round + "/publish"),
                Map.of("outcome", outcome, "groupOpinion", "请按评审意见处理"));
    }

    private ResultActions decide(UserPrincipal advisor, UUID version, String decision) throws Exception {
        return call(advisor, post("/api/v1/advisor/tasks/" + version + "/decision"),
                Map.of("decision", decision, "comment", "已审阅修改方案"));
    }

    private void assertProgress(UserPrincipal student, String state) throws Exception {
        call(student, get("/api/v1/me/defense-management"), null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.eligibility").value(state));
    }

    private void prepareRevisionDraft(UserPrincipal student, UserPrincipal advisor) throws Exception {
        call(admin, put("/api/v1/admin/students/" + student.id() + "/advisor"), Map.of("advisorId", advisor.id()))
                .andExpect(status().isOk());
        var draft = jdbc.queryForObject("""
                SELECT d.id FROM report_draft d JOIN student_report r ON r.id = d.report_id WHERE r.student_id = ?
                """, UUID.class, student.id());
        var file = fixtureFile(student);
        jdbc.update("INSERT INTO report_draft_course(draft_id, position, name, credits, grade) VALUES (?, 0, '课程', 2, '80')", draft);
        jdbc.update("""
                INSERT INTO report_draft_plan(id, draft_id, position, start_date, end_date, work, outcome)
                VALUES (?, ?, 0, '2035-01-01', '2035-02-01', '调研', '设计方案')
                """, UUID.randomUUID(), draft);
        for (String section : cn.paperly.documents.ReportData.SECTION_KEYS) {
            jdbc.update("INSERT INTO report_draft_section(draft_id, section, file_id) VALUES (?, ?, ?)", draft, section, file.id());
        }
    }

    private UUID submitRevision(UserPrincipal student, String topic) throws Exception {
        String draftPath = "/api/v1/me/opening-report/draft";
        long revision = jdbc.queryForObject("""
                SELECT d.revision FROM report_draft d JOIN student_report r ON r.id = d.report_id WHERE r.student_id = ?
                """, Long.class, student.id());
        call(student, patch(draftPath + "/basic-info"), Map.of(
                "expectedRevision", revision, "topic", topic, "reportDate", "2035-01-05")).andExpect(status().isOk());
        UUID job = id(call(student, post(draftPath + "/document-jobs"), Map.of("expectedRevision", revision + 1))
                .andExpect(status().isOk()));
        // The document worker's real conversions are covered by ReportPreparationIntegrationTest.
        var file = fixtureFile(student);
        jdbc.update("UPDATE document_job SET status = 'SUCCEEDED', word_file_id = ?, pdf_file_id = ? WHERE id = ?", file.id(), file.id(), job);
        return id(call(student, post(draftPath + "/submit"), Map.of("jobId", job, "expectedRevision", revision + 1))
                .andExpect(status().isOk()));
    }

    private int count(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM defense_session_assignment WHERE session_id = ? AND state = 'ACTIVE'", Integer.class, id);
    }

    private UUID createSession(String date) throws Exception {
        return id(call(admin, post(ADMIN_SESSIONS), Map.of("groupId", group, "date", date, "period", "MORNING",
                "location", "教学楼 301", "bookingOpensAt", EXACT.minusSeconds(3600), "bookingClosesAt", EXACT.plusSeconds(3600)))
                .andExpect(status().isCreated()));
    }

    private ResultActions book(UserPrincipal student, UUID target) throws Exception {
        return call(student, post(BOOKINGS), Map.of("sessionId", target));
    }

    private ResultActions book(UserPrincipal student, UUID target, UUID key) throws Exception {
        return call(student, post(BOOKINGS).header("Idempotency-Key", key.toString()), Map.of("sessionId", target));
    }

    private ResultActions assign(UserPrincipal student, UUID target) throws Exception {
        return call(admin, post(ADMIN_ASSIGNMENTS), Map.of("sessionId", target, "studentId", student.id(), "reason", "协调补约"));
    }

    private UserPrincipal approvedStudent() throws Exception {
        var student = user("STUDENT");
        UUID report = UUID.randomUUID();
        jdbc.update("INSERT INTO student_profile(user_id, college, major, class_name) VALUES (?, '学院', '专业', '班级')", student.id());
        jdbc.update("INSERT INTO student_report(id, student_id) VALUES (?, ?)", report, student.id());
        jdbc.update("INSERT INTO report_draft(id, report_id) VALUES (?, ?)", UUID.randomUUID(), report);
        version(student, 1, true);
        return student;
    }

    private UUID version(UserPrincipal student, int number, boolean approved) throws Exception {
        var report = jdbc.queryForObject("SELECT id FROM student_report WHERE student_id = ?", UUID.class, student.id());
        var draft = jdbc.queryForObject("SELECT id FROM report_draft WHERE report_id = ?", UUID.class, report);
        var pdf = fixtureFile(student);
        var job = UUID.randomUUID();
        var version = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO document_job(id, draft_id, owner_id, revision, input_json, input_hash, status, word_file_id, pdf_file_id)
                VALUES (?, ?, ?, ?, '{}', repeat('0', 64), 'SUCCEEDED', ?, ?)
                """, job, draft, student.id(), number, pdf.id(), pdf.id());
        jdbc.update("""
                INSERT INTO report_version(id, report_id, number, job_id, snapshot, word_file_id, pdf_file_id, lifecycle)
                VALUES (?, ?, ?, ?, '{}', ?, ?, ?)
                """, version, report, number, job, pdf.id(), pdf.id(), approved ? "REVIEWED" : "OPEN");
        jdbc.update("UPDATE student_report SET latest_nonwithdrawn_version_id = ? WHERE id = ?", version, report);
        if (approved) {
            jdbc.update("""
                    INSERT INTO report_review(version_id, review_type, decision, reviewer_id, comment, reviewed_at)
                    VALUES (?, 'PRE_DEFENSE', 'APPROVED', ?, '通过', ?)
                    """, version, teacher.id(), DefenseQueries.at(EXACT.minusSeconds(60)));
            jdbc.update("UPDATE student_report SET current_defense_version_id = ? WHERE id = ?", version, report);
        }
        return version;
    }

    private ReportFiles.FileInfo fixtureFile(UserPrincipal student) throws Exception {
        var fixture = Files.createTempFile("paperly-defense-report", ".pdf");
        ReportFiles.FileInfo pdf;
        try {
            Files.writeString(fixture, "%PDF-1.4\ntest");
            pdf = files.save(fixture, student.id(), "PDF", "report.pdf");
        } finally { Files.deleteIfExists(fixture); }
        return pdf;
    }

    private UserPrincipal user(String role) {
        var id = UUID.randomUUID();
        var login = role.charAt(0) + id.toString().substring(0, 16);
        jdbc.update("INSERT INTO app_user(id, login_name, name, role) VALUES (?, ?, ?, ?)", id, login, login, role);
        return new UserPrincipal(id, login, login, role, 0);
    }

    private ResultActions call(UserPrincipal actor, MockHttpServletRequestBuilder request, Object body) throws Exception {
        var auth = new UsernamePasswordAuthenticationToken(actor, null, List.of(new SimpleGrantedAuthority("ROLE_" + actor.role())));
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return mvc.perform(request.with(authentication(auth)).with(csrf()));
    }

    private UUID id(ResultActions result) throws Exception {
        JsonNode data = json.readTree(result.andReturn().getResponse().getContentAsString());
        return UUID.fromString(data.path("id").asText());
    }
}
