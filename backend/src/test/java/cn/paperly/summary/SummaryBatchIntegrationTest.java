package cn.paperly.summary;

import cn.paperly.PaperlyApplication;
import cn.paperly.documents.ReportSummaryText;
import cn.paperly.files.ReportFiles;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import cn.paperly.identity.UserPrincipal;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Isolated PostgreSQL/RabbitMQ and the production Worker; no provider credentials in normal regression. */
@SpringBootTest(classes = PaperlyApplication.class, properties = {"paperly.defense.poll-ms=3600000", "paperly.summary.enabled=true"})
@AutoConfigureMockMvc
@Testcontainers
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class SummaryBatchIntegrationTest {
    @Container @ServiceConnection static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    @Container static final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    @Container static final GenericContainer<?> rabbit = new GenericContainer<>("rabbitmq:4.1-management-alpine")
            .withExposedPorts(5672).withEnv("RABBITMQ_DEFAULT_USER", "batch_test").withEnv("RABBITMQ_DEFAULT_PASS", "batch_test");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        r.add("spring.data.redis.host", redis::getHost);
        r.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired ReportFiles files;
    @Autowired MockMvc mvc;
    record Fixture(UUID version, UUID round, UUID teacher, UUID word) {}
    record Run(Fixture fixture, SummaryJobs jobs, JsonNode sample, String mode) {}

    private SummaryJobs jobs(SummaryPipeline.Delivery delivery) {
        return new SummaryJobs(jdbc, json, true, "deepseek-v4.1-flash-1214", 8192, delivery);
    }

    @Test
    void snapshotsAreIdempotentAndMonotonicAndExpiredWorkersCannotOverwriteARetry() throws Exception {
        var f = fixture(Path.of(System.getProperty("paperly.report.initial-template")));
        var jobs = jobs(SummaryPipeline.Delivery.STAGED);
        jobs.request(f.version(), f.round(), f.teacher());
        UUID id = summaryId(f);
        var pool = Executors.newFixedThreadPool(2);
        SummaryJobs.Claim claim;
        try {
            var claims = pool.invokeAll(List.<Callable<SummaryJobs.Claim>>of(() -> jobs.claim(id), () -> jobs.claim(id)));
            var winners = new ArrayList<SummaryJobs.Claim>();
            for (var c : claims) if (c.get() != null) winners.add(c.get());
            assertThat(winners).hasSize(1);
            claim = winners.get(0);
        } finally { pool.shutdownNow(); }
        var p = new ReportSummaryText().read(Path.of(System.getProperty("paperly.report.initial-template")));
        var excerpt = new SummaryPipeline.Excerpt("problem", List.of(new SummaryPipeline.ParagraphRef(p.get(0).id(), p.get(0).sectionTitle(), p.get(0).text())));
        var first = List.of(excerpt);
        assertThat(jobs.saveEvidence(claim, first, List.of("problem"))).isTrue();
        var firstAt = jdbc.queryForObject("SELECT first_evidence_at FROM defense_report_summary_attempt WHERE token=?", java.sql.Timestamp.class, claim.token());
        assertThat(jobs.saveEvidence(claim, first, List.of("problem"))).isTrue();
        assertThat(jdbc.queryForObject("SELECT first_evidence_at FROM defense_report_summary_attempt WHERE token=?", java.sql.Timestamp.class, claim.token())).isEqualTo(firstAt);
        assertThat(jobs.saveEvidence(claim, List.of(), List.of())).isFalse();
        jdbc.update("UPDATE defense_report_summary SET lease_until=clock_timestamp()-interval '1 second' WHERE id=?", id);
        assertThat(jobs.saveEvidence(claim, first, SummaryPipeline.CATEGORIES)).isFalse();
        jobs.expire();
        assertThat(jobs.read(f.version(), f.round(), f.teacher()).excerpts()).isEqualTo(first);
        jobs.request(f.version(), f.round(), f.teacher());
        var retry = jobs.claim(id);
        assertThat(retry.previousEvidence()).isEqualTo(first);
        assertThat(retry.selectedCategories()).containsExactly("problem");
        assertThat(retry.wordFileId()).isEqualTo(f.word());
        assertThat(jobs.saveEvidence(claim, first, SummaryPipeline.CATEGORIES)).isFalse();
        jobs.complete(claim, new SummaryPipeline.Output(List.of(), List.of(), null, new SummaryPipeline.Metrics(0,0,0,0)), null, null);
        assertThat(jobs.read(f.version(), f.round(), f.teacher()).status()).isEqualTo("RUNNING");
        assertThat(jobs.saveEvidence(retry, first, SummaryPipeline.CATEGORIES)).isTrue();
        jobs.complete(retry, new SummaryPipeline.Output(first, List.of(), "SUMMARY_NOT_SUPPORTED", new SummaryPipeline.Metrics(0,0,0,0)), null,
                new SummaryJobs.Usage(20, 10, 5, 2, true));
        jobs.complete(retry, null, "MODEL_TIMEOUT", new SummaryJobs.Usage(999, 999, 999, 999, false));
        assertThat(jdbc.queryForObject("SELECT model_calls FROM defense_report_summary_attempt WHERE token=?", Integer.class, retry.token())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT error_code FROM defense_report_summary_attempt WHERE token=?", String.class, retry.token())).isEqualTo("SUMMARY_NOT_SUPPORTED");
        assertThat(jobs.read(f.version(), f.round(), f.teacher()).evidenceComplete()).isTrue();
        assertThat(jobs.read(f.version(), f.round(), f.teacher()).excerpts()).isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM defense_report_summary_attempt WHERE summary_id=?", Integer.class, id)).isEqualTo(2);
        assertThat(jobs(SummaryPipeline.Delivery.BULK).read(f.version(), f.round(), f.teacher()).status()).isEqualTo("NOT_REQUESTED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"rest", "write", "verify"})
    void independentWorkerRetainsEvidenceOnLaterFailuresAndRetriesOnlyUnfinishedWork(String failingStage) throws Exception {
        JsonNode sample = samples().get(0);
        Path word = sampleWord(sample, Files.createTempDirectory("paperly-batch-test"));
        var f = fixture(word);
        var run = new Run(f, jobs(SummaryPipeline.Delivery.STAGED), sample, "mock");
        var current = new AtomicReference<>(run);
        var firstCalls = new AtomicInteger();
        var fail = new AtomicBoolean(true);
        HttpServer gateway = gateway(current, firstCalls, fail, failingStage, false, null);
        try (var worker = worker("http://127.0.0.1:" + gateway.getAddress().getPort() + "/v1", "mock-key")) {
            run.jobs().request(f.version(), f.round(), f.teacher());
            var failed = await(run, "FAILED");
            assertThat(failed.excerpts()).isNotEmpty();
            assertThat(failed.items()).isEmpty();
            assertThat(failed.evidenceComplete()).isEqualTo(!"rest".equals(failingStage));
            assertThat(firstCalls).hasValue(1);
            var principal = new UserPrincipal(f.teacher(), "mock-teacher", "模拟评委", "TEACHER", 0);
            var auth = new UsernamePasswordAuthenticationToken(principal, null, List.of(new SimpleGrantedAuthority("ROLE_TEACHER")));
            UUID pdf = jdbc.queryForObject("SELECT pdf_file_id FROM report_version WHERE id=?", UUID.class, f.version());
            mvc.perform(get("/api/v1/files/" + pdf).with(authentication(auth))).andExpect(status().isOk());
            mvc.perform(put("/api/v1/defense-teacher/rounds/" + f.round() + "/my-score").with(authentication(auth)).with(csrf())
                    .contentType("application/json").content("{\"score\":70,\"comment\":\"失败后仍可评分\"}"))
                    .andExpect(status().isOk());
            run.jobs().request(f.version(), f.round(), f.teacher());
            var done = await(run, "SUCCEEDED");
            assertThat(done.items()).isNotEmpty();
            assertThat(done.evidenceComplete()).isTrue();
            assertThat(firstCalls).hasValue(1);
            assertThat(done.excerpts()).containsAll(failed.excerpts());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM defense_report_summary_attempt WHERE summary_id=? AND extracted_at IS NOT NULL", Integer.class, summaryId(f))).isEqualTo(2);
        } finally { gateway.stop(0); }
    }

    @Test
    @EnabledIfSystemProperty(named = "paperly.batch.benchmark", matches = "true")
    void browserComparisonUsingProductionComponentPollingPersistenceAndWorker() throws Exception {
        String mode = System.getProperty("paperly.batch.mode", "mock");
        boolean live = "live".equals(mode);
        String key = live ? System.getenv().getOrDefault("PAPERLY_AIHUBMIX_API_KEY", "") : "mock-key";
        assertThat(key).as("Live benchmark requires a process credential").isNotBlank();
        Path output = Files.createTempDirectory(Path.of("..", "output", "summary-delivery", mode).toAbsolutePath().normalize(), "run-");
        var samples = samples();
        json.writerWithDefaultPrettyPrinter().writeValue(output.resolve("samples.json").toFile(), samples);
        var current = new AtomicReference<Run>();
        HttpServer gateway = live ? null : gateway(current, new AtomicInteger(), new AtomicBoolean(false), "", true, output);
        String endpoint = live ? System.getenv().getOrDefault("PAPERLY_SUMMARY_BASE_URL", "https://aihubmix.com/v1")
                : "http://127.0.0.1:" + gateway.getAddress().getPort() + "/v1";
        HttpServer bridge = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var bridgeExecutor = Executors.newCachedThreadPool();
        bridge.setExecutor(bridgeExecutor);
        bridge.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                Object response;
                if (path.equals("/bench/setup")) {
                    var input = json.readTree(exchange.getRequestBody());
                    var sample = samples.get(input.path("sample").asInt());
                    Path word = sampleWord(sample, output);
                    var f = fixture(word);
                    var delivery = SummaryPipeline.Delivery.valueOf(input.path("delivery").asText());
                    var run = new Run(f, jobs(delivery), sample, mode);
                    current.set(run);
                    response = Map.of("round", f.round(), "sample", sample.path("id").asText(),
                            "cached", !run.jobs().read(f.version(), f.round(), f.teacher()).status().equals("NOT_REQUESTED"),
                            "wordSha256", ReportFiles.hash(word));
                } else if (path.equals("/bench/metrics")) {
                    Run r = current.get();
                    response = metrics(r);
                } else if (path.endsWith("/auth/csrf")) {
                    response = Map.of("token", "benchmark-only", "headerName", "X-CSRF-TOKEN");
                } else if (path.endsWith("/report-summary")) {
                    Run r = current.get(); var f = r.fixture();
                    response = exchange.getRequestMethod().equals("POST") ? r.jobs().request(f.version(), f.round(), f.teacher())
                            : r.jobs().read(f.version(), f.round(), f.teacher());
                } else { exchange.sendResponseHeaders(404, -1); return; }
                byte[] bytes = json.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (Exception error) {
                var trace = new java.io.StringWriter(); error.printStackTrace(new java.io.PrintWriter(trace));
                Files.writeString(output.resolve("bridge-errors.log"), trace.toString(), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            }
        });
        bridge.start();
        try (var worker = worker(endpoint, key)) {
            var process = new ProcessBuilder("node", "bench/summary-delivery.mjs", "http://127.0.0.1:" + bridge.getAddress().getPort(), output.toString(),
                    System.getProperty("paperly.batch.rounds", "2"), mode).directory(Path.of("..", "frontend").toFile()).redirectErrorStream(true).redirectOutput(output.resolve("browser.log").toFile()).start();
            try {
                assertThat(process.waitFor(30, TimeUnit.MINUTES)).as("Browser benchmark deadline").isTrue();
                assertThat(process.exitValue()).as("See " + output.resolve("browser.log")).isZero();
            } finally { if (process.isAlive()) process.destroyForcibly(); }
        } finally { bridge.stop(0); bridgeExecutor.shutdownNow(); if (gateway != null) gateway.stop(0); }
        System.out.println("Summary delivery benchmark saved to " + output);
    }

    private Map<String, Object> metrics(Run r) throws Exception {
        var row = new LinkedHashMap<>(jdbc.queryForMap("""
                SELECT a.*, extract(epoch FROM (started_at-a.requested_at))*1000 AS queue_ms,
                    extract(epoch FROM (first_evidence_at-a.requested_at))*1000 AS first_persist_ms,
                    extract(epoch FROM (all_evidence_at-a.requested_at))*1000 AS all_persist_ms,
                    extract(epoch FROM (summary_ready_at-a.requested_at))*1000 AS ready_ms
                FROM defense_report_summary_attempt a WHERE summary_id=? ORDER BY started_at DESC LIMIT 1
                """, summaryId(r.fixture())));
        var view = r.jobs().read(r.fixture().version(), r.fixture().round(), r.fixture().teacher());
        row.put("view", view);
        Path copyDir = Files.createTempDirectory("paperly-check-word");
        Path copy = copyDir.resolve("locked.docx");
        try {
            files.copyVerified(r.fixture().word(), copy);
            row.put("originals", new ReportSummaryText().read(copy));
        } finally { Files.deleteIfExists(copy); Files.deleteIfExists(copyDir); }
        row.put("expected", r.sample().path("expected"));
        return row;
    }

    private ConfigurableApplicationContext worker(String endpoint, String key) {
        return new SpringApplicationBuilder(PaperlyApplication.class).run(
                "--spring.main.web-application-type=none", "--spring.profiles.active=local",
                "--spring.datasource.url=" + postgres.getJdbcUrl(), "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(), "--spring.rabbitmq.host=" + rabbit.getHost(),
                "--spring.rabbitmq.port=" + rabbit.getMappedPort(5672), "--spring.rabbitmq.username=batch_test", "--spring.rabbitmq.password=batch_test",
                "--paperly.summary.worker-enabled=true", "--paperly.summary.api-key=" + key, "--paperly.summary.base-url=" + endpoint,
                "--paperly.summary.timeout-seconds=35", "--paperly.summary.dispatch-ms=100", "--paperly.summary.concurrency=1",
                "--paperly.storage.mode=local", "--paperly.storage.directory=" + System.getProperty("paperly.storage.directory"));
    }

    private SummaryJobs.View await(Run r, String status) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < until) {
            var f = r.fixture(); var v = r.jobs().read(f.version(), f.round(), f.teacher());
            if (v.status().equals(status)) return v;
            Thread.sleep(50);
        }
        throw new AssertionError("Expected " + status);
    }

    private HttpServer gateway(AtomicReference<Run> run, AtomicInteger firstCalls, AtomicBoolean fail,
                               String failingStage, boolean delayed, Path output) throws Exception {
        var gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var request = json.readTree(exchange.getRequestBody());
                var input = json.readTree(request.path("messages").get(1).path("content").asText());
                var expected = run.get().sample().path("expected");
                String stage = input.has("claims") ? "verify" : input.has("evidence") ? "write"
                        : !input.has("categories") ? "bulk" : input.path("categories").get(0).asText().equals("problem") ? "first" : "rest";
                if (stage.equals("first")) firstCalls.incrementAndGet();
                if (stage.equals(failingStage) && fail.compareAndSet(true, false)) { exchange.sendResponseHeaders(429, -1); return; }
                Map<String, ?> response;
                if (stage.equals("verify")) {
                    var verdicts = json.createArrayNode();
                    for (var claim : input.path("claims")) {
                        boolean supported = false;
                        for (var gold : expected.path("claims")) if (gold.path("text").equals(claim.path("text"))) supported = true;
                        verdicts.addObject().put("id", claim.path("id").asText()).put("verdict", supported ? "SUPPORTED" : "INSUFFICIENT");
                    }
                    response = Map.of("verdicts", verdicts);
                } else if (stage.equals("write")) {
                    var claims = expected.path("claims").deepCopy();
                    // Deliberately unsupported semantic claim reaches verification; numeric/future guards do not suffice.
                    var unsafe = ((com.fasterxml.jackson.databind.node.ArrayNode) claims).addObject();
                    unsafe.put("id", "C10").put("key", "problem").put("text", "项目存在火星移民需求。");
                    unsafe.putArray("evidenceIds").add("1.1");
                    response = Map.of("claims", claims);
                } else {
                    var groups = json.createArrayNode();
                    for (var group : expected.path("selection")) {
                        if (!input.has("categories") || input.path("categories").toString().contains("\"" + group.path("category").asText() + "\"")) groups.add(group);
                    }
                    response = Map.of("groups", groups);
                }
                if (delayed) {
                    long delay = switch (stage) { case "bulk" -> 4500; case "first" -> 700; case "rest" -> 4700; case "write" -> 1000; default -> 700; };
                    try { Thread.sleep(delay); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                String content = json.writeValueAsString(response);
                int promptTokens = (request.toString().length() + 3) / 4; // Synthetic usage, not a provider tokenizer.
                int completionTokens = (content.length() + 3) / 4;
                if (output != null) synchronized (json) {
                    Files.writeString(output.resolve("model-exchanges.jsonl"), json.writeValueAsString(Map.of("sample", run.get().sample().path("id").asText(),
                            "delivery", input.has("categories") ? "STAGED" : stage.equals("bulk") ? "BULK" : "shared", "stage", stage,
                            "request", request, "response", response, "syntheticPromptTokens", promptTokens,
                            "syntheticCompletionTokens", completionTokens)) + "\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                }
                byte[] bytes = json.writeValueAsBytes(Map.of("id", "synthetic-batch", "model", "deepseek-v4.1-flash-1214",
                        "choices", List.of(Map.of("index", 0, "finish_reason", "stop", "message", Map.of("role", "assistant", "content", content))),
                        "usage", Map.of("prompt_tokens", promptTokens, "completion_tokens", completionTokens, "total_tokens", promptTokens+completionTokens, "prompt_tokens_details", Map.of("cached_tokens", 0))));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes);
            }
        });
        gateway.start(); return gateway;
    }

    private List<JsonNode> samples() throws Exception {
        // One frozen development sample for each of the six scenarios; holdout is untouched.
        var samples = new ArrayList<JsonNode>();
        var seen = new HashSet<String>();
        try (var in = getClass().getResourceAsStream("/summary-evaluation/development.jsonl")) {
            for (String line : new String(Objects.requireNonNull(in).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines().toList()) {
                var sample = json.readTree(line); if (seen.add(sample.path("scenario").asText())) samples.add(sample);
            }
        }
        return samples;
    }

    private Path sampleWord(JsonNode sample, Path dir) throws Exception {
        Path path = dir.resolve(sample.path("id").asText() + ".docx");
        if (Files.exists(path)) return path;
        try (var doc = new XWPFDocument()) {
            String[] titles = {"一、立题依据", "二、研究内容和目标", "三、研究方案设计及可行性分析", "四、本研究课题可能的创新之处", "五、研究基础与工作条件"};
            for (int section = 1; section <= 5; section++) {
                var cell = doc.createTable(1, 1).getRow(0).getCell(0);
                cell.getParagraphs().get(0).createRun().setText(titles[section-1]);
                for (var p : sample.path("paragraphs")) if (p.path("sectionId").asInt() == section) cell.addParagraph().createRun().setText(p.path("text").asText());
            }
            var table = doc.createTable(1, 1); table.getRow(0).getCell(0).setText("工作计划");
            var header = table.createRow(); header.getCell(0).setText("时间"); header.addNewTableCell().setText("研究内容"); header.addNewTableCell().setText("预期效果");
            for (var p : sample.path("paragraphs")) if (p.path("sectionId").asText().equals("6")) {
                var row = table.createRow(); row.getCell(0).setText("2026");
                while (row.getTableCells().size() < 3) row.addNewTableCell();
                row.getCell(1).setText(p.path("text").asText());
            }
            try (var out = Files.newOutputStream(path)) { doc.write(out); }
        }
        return path;
    }

    private UUID summaryId(Fixture f) {
        return jdbc.queryForObject("SELECT id FROM defense_report_summary WHERE report_version_id=?", UUID.class, f.version());
    }

    private Fixture fixture(Path wordPath) throws Exception {
        UUID student = UUID.randomUUID(), teacher = UUID.randomUUID(), report = UUID.randomUUID(), draft = UUID.randomUUID(),
                job = UUID.randomUUID(), version = UUID.randomUUID(), group = UUID.randomUUID(), session = UUID.randomUUID(), assignment = UUID.randomUUID(), round = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id,login_name,name,role) VALUES (?,?,'模拟学生','STUDENT'),(?,?,'模拟评委','TEACHER')", student, "S"+student.toString().substring(0,20), teacher, "T"+teacher.toString().substring(0,20));
        jdbc.update("INSERT INTO student_profile(user_id,college,major,class_name) VALUES (?,'学院','专业','班级')", student);
        jdbc.update("INSERT INTO student_report(id,student_id) VALUES (?,?)", report, student);
        jdbc.update("INSERT INTO report_draft(id,report_id) VALUES (?,?)", draft, report);
        UUID word = files.save(wordPath, student, "DOCX", "synthetic.docx").id();
        Path pdfPath = Files.createTempFile("paperly-batch", ".pdf");
        UUID pdf;
        try {
            Files.writeString(pdfPath, "%PDF-1.4\nsynthetic preview fixture");
            pdf = files.save(pdfPath, student, "PDF", "synthetic.pdf").id();
        } finally { Files.deleteIfExists(pdfPath); }
        jdbc.update("INSERT INTO document_job(id,draft_id,owner_id,revision,input_json,input_hash,status,word_file_id,pdf_file_id) VALUES (?,?,?,1,'{}',repeat('0',64),'SUCCEEDED',?,?)", job,draft,student,word,pdf);
        jdbc.update("INSERT INTO report_version(id,report_id,number,job_id,snapshot,word_file_id,pdf_file_id,lifecycle) VALUES (?,?,1,?,'{}',?,?,'REVIEWED')", version,report,job,word,pdf);
        // Deferred leader/member FK requires a single transaction, here via one SQL statement.
        jdbc.update("WITH g AS (INSERT INTO defense_group(id,name,leader_id) VALUES (?,?,?) RETURNING id) INSERT INTO defense_group_member(group_id,teacher_id) SELECT id,? FROM g", group,group.toString(),teacher,teacher);
        jdbc.update("INSERT INTO defense_session(id,group_id,starts_at,ends_at,location,booking_opens_at,booking_closes_at,state) VALUES (?,?,now()-interval '1 minute',now()+interval '1 hour','测试',now()-interval '1 day',now()-interval '2 minutes','STARTED')",session,group);
        jdbc.update("INSERT INTO defense_session_assignment(id,session_id,student_id,expected_round,seat_number,state,source,created_by) VALUES (?,?,?,1,1,'USED','STUDENT',?)",assignment,session,student,student);
        jdbc.update("INSERT INTO defense_round(id,assignment_id,student_id,session_id,number,locked_report_version_id,state,locked_group_name) VALUES (?,?,?,?,1,?,'IN_PROGRESS','模拟组')",round,assignment,student,session,version);
        jdbc.update("INSERT INTO defense_round_teacher(round_id,teacher_id,leader) VALUES (?,?,true)",round,teacher);
        return new Fixture(version,round,teacher,word);
    }
}
