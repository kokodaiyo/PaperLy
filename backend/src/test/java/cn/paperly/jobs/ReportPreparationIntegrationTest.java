package cn.paperly.jobs;

import cn.paperly.identity.UserPrincipal;
import cn.paperly.report.TemplateService;
import com.fasterxml.jackson.databind.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"paperly.report.word-validation-concurrency=4", "paperly.report.word-validation-wait-seconds=1"})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Testcontainers
@org.springframework.test.annotation.DirtiesContext
class ReportPreparationIntegrationTest {
    @Container @ServiceConnection static PostgreSQLContainer<?> postgres=new PostgreSQLContainer<>("postgres:17-alpine");
    @DynamicPropertySource static void storage(DynamicPropertyRegistry r) {
        String endpoint = System.getenv("PAPERLY_TEST_MINIO_ENDPOINT");
        if (endpoint != null && !endpoint.isBlank()) {
            r.add("paperly.storage.mode", () -> "minio");
            r.add("paperly.storage.endpoint", () -> endpoint);
            r.add("paperly.storage.bucket", () -> "paperly-test-" + System.currentTimeMillis());
        }
    }
    static final String BASE="/api/v1/me/opening-report",DRAFT=BASE+"/draft";
    static final String TASKS = "/api/v1/advisor/tasks", NOTIFICATIONS = "/api/v1/me/notifications";
    static final UUID STUDENT=UUID.fromString("00000000-0000-0000-0000-000000000001"),TEACHER=UUID.fromString("00000000-0000-0000-0000-000000000002");
    @Autowired MockMvc mvc;@Autowired ObjectMapper mapper;@Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;@Autowired DocumentJobs jobs;@Autowired cn.paperly.files.ReportFiles files;
    @Autowired cn.paperly.files.PrivateStorage privateStorage;
    @MockitoSpyBean TemplateService templates;
    UUID other;
    @BeforeEach void reset()throws Exception{
        jdbc.execute("TRUNCATE student_report, notification_outbox, user_notification CASCADE");
        other=UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id,login_name,name,role) VALUES (?,?,'其他学生','STUDENT')",other,"S"+other.toString().substring(0,10));
        jdbc.update("INSERT INTO student_profile(user_id,college,major,class_name) VALUES (?,'学院','专业','班级')",other);
        call(post(DRAFT)).andExpect(status().isOk());
    }
    @Test void overviewAndCourseValidationNeverPartiallyImport()throws Exception{
        call(get(BASE+"/overview")).andExpect(jsonPath("$.missing.length()").value(8));
        var bad=preview(excel(new String[][]{{"数学","1.2","90"},{"英语","2","未知"},{"重修","1","60"},{"重修","1","80"}}));
        assertThat(bad.path("canConfirm").asBoolean()).isFalse();assertThat(bad.path("errorRows").asInt()).isEqualTo(4);
        call(get(DRAFT)).andExpect(jsonPath("$.revision").value(0)).andExpect(jsonPath("$.courses").isEmpty());
        call(post(DRAFT+"/document-jobs").contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":0}"))
                .andExpect(status().isUnprocessableEntity());
    }
    @Test void confirmationReplacesAtomicallyIsOwnedExpiresAndIsIdempotent()throws Exception{
        var p=preview(excel(new String[][]{{"数学","2.5","59"},{"数学","2.5","优秀"}}));String id=p.path("previewId").asText();
        as(post(DRAFT+"/courses/confirm").contentType(MediaType.APPLICATION_JSON).content("{\"previewId\":\""+id+"\",\"expectedRevision\":0}"),other,"STUDENT").andExpect(status().isNotFound());
        confirm(id,0).andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(1)).andExpect(jsonPath("$.courses.length()").value(2));
        confirm(id,0).andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(1));
        var p2=preview(excel(new String[][]{{"英语","1","合格"}}));String id2=p2.path("previewId").asText();
        confirm(id2,0).andExpect(status().isConflict());
        confirm(id2,1).andExpect(status().isOk()).andExpect(jsonPath("$.courses.length()").value(1)).andExpect(jsonPath("$.revision").value(2));
        confirm(id,0).andExpect(jsonPath("$.courses[0].name").value("英语"));
        var expired=preview(excel(new String[][]{{"物理","1","80"}})).path("previewId").asText();
        jdbc.update("UPDATE course_import_preview SET expires_at=clock_timestamp()-interval '1 second' WHERE id=?",UUID.fromString(expired));
        confirm(expired,2).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMPORT_PREVIEW_EXPIRED"));
    }
    @Test void invalidUploadsAndSectionsLeavePreviousFilesIntact()throws Exception{
        call(multipart(DRAFT+"/sections/unknown").file(word("rationale")).param("expectedRevision","0").with(r->{r.setMethod("PUT");return r;})).andExpect(status().isBadRequest());
        call(multipart(DRAFT+"/sections/rationale").file(new MockMultipartFile("file","broken.docx","application/octet-stream",new byte[]{1,2,3})).param("expectedRevision","0").with(r->{r.setMethod("PUT");return r;})).andExpect(status().isUnprocessableEntity());
        upload("rationale",0).andExpect(status().isOk());
        var first=json(call(get(DRAFT))).at("/sections/rationale/id").asText();
        upload("rationale",0).andExpect(status().isConflict());
        upload("rationale",1).andExpect(status().isOk());
        call(get("/api/v1/files/"+first)).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"));
        as(get("/api/v1/files/"+first),TEACHER,"TEACHER").andExpect(status().isNotFound());
        call(get(DRAFT)).andExpect(jsonPath("$.revision").value(2));
    }
    @Test void saturatedWordValidationWaitsOutsideTransactionsAndKeepsTheDraft() throws Exception {
        var admitted = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            admitted.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(templates).id();

        var requests = Executors.newFixedThreadPool(4);
        var responses = new ArrayList<Future<Integer>>();
        try {
            for (int i = 0; i < 4; i++) {
                responses.add(requests.submit(() -> upload("rationale", 0).andReturn().getResponse().getStatus()));
            }
            assertThat(admitted.await(10, TimeUnit.SECONDS)).isTrue();
            upload("rationale", 0).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("WORD_VALIDATION_BUSY"));
            call(get(DRAFT)).andExpect(jsonPath("$.revision").value(0)).andExpect(jsonPath("$.sections").isEmpty());
            release.countDown();
            var statuses = new ArrayList<Integer>();
            for (var response : responses) statuses.add(response.get(10, TimeUnit.SECONDS));
            assertThat(statuses).containsExactlyInAnyOrder(200, 409, 409, 409);
            call(get(DRAFT)).andExpect(jsonPath("$.revision").value(1));
        } finally {
            release.countDown();
            requests.shutdownNow();
        }
    }
    @Test void taskDeduplicationSnapshotStalenessAndOwnership()throws Exception{
        prepare();long rev=revision();var first=generate(rev);var again=generate(rev);assertThat(first.path("id")).isEqualTo(again.path("id"));
        as(get("/api/v1/document-jobs/"+first.path("id").asText()),other,"STUDENT").andExpect(status().isNotFound());
        call(patch(DRAFT+"/basic-info").contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":"+rev+",\"topic\":\"新课题\",\"reportDate\":\"2026-12-17\"}")).andExpect(status().isOk());
        call(get("/api/v1/document-jobs/"+first.path("id").asText())).andExpect(jsonPath("$.stale").value(true));
        call(post(DRAFT+"/document-jobs").contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":"+(rev+1)+"}")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DOCUMENT_JOB_IN_PROGRESS"));
        var saved=jdbc.queryForObject("SELECT input_json->'data'->'basicInfo'->>'topic' FROM document_job WHERE id=?",String.class,UUID.fromString(first.path("id").asText()));
        assertThat(saved).isEqualTo("真实报告生成测试");
    }
    @Test void concurrentGenerationOnlyCreatesOneDurableTask()throws Exception{
        prepare();long revision=revision();var gate=new CountDownLatch(1);
        var first=CompletableFuture.supplyAsync(()->concurrentGenerate(gate,revision));
        var second=CompletableFuture.supplyAsync(()->concurrentGenerate(gate,revision));
        gate.countDown();assertThat(first.get()).isEqualTo(second.get());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM document_job",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM document_dispatch",Integer.class)).isEqualTo(1);
    }
    private String concurrentGenerate(CountDownLatch gate,long revision){try{gate.await();return generate(revision).path("id").asText();}catch(Exception e){throw new RuntimeException(e);}}

    @Test void realWordPdfGenerationSubmissionHistoryWithdrawalAndAuthorization()throws Exception{
        prepare();long rev=revision();var created=generate(rev);String id=created.path("id").asText();
        worker(soffice()).receive(id);
        var job=json(call(get("/api/v1/document-jobs/"+id)).andExpect(jsonPath("$.status").value("SUCCEEDED")));
        String word=job.path("wordFileId").asText(),pdf=job.path("pdfFileId").asText();
        worker(soffice()).receive(id);
        call(get("/api/v1/document-jobs/"+id)).andExpect(jsonPath("$.attempts").value(1))
                .andExpect(jsonPath("$.wordFileId").value(word)).andExpect(jsonPath("$.pdfFileId").value(pdf));
        var full=call(get("/api/v1/files/"+pdf)).andExpect(status().isOk()).andExpect(content().contentType("application/pdf")).andReturn().getResponse().getContentAsByteArray();
        assertThat(new String(full,0,4,java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo("%PDF");
        call(get("/api/v1/files/"+pdf).header("Range","bytes=0-3")).andExpect(status().isPartialContent()).andExpect(content().bytes(Arrays.copyOf(full,4)));
        as(get("/api/v1/files/"+word),TEACHER,"TEACHER").andExpect(status().isNotFound());
        jdbc.update("UPDATE app_user SET name='临时变更' WHERE id=?",STUDENT);
        submit(id,rev).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DOCUMENT_STALE"));
        jdbc.update("UPDATE app_user SET name='演示学生' WHERE id=?",STUDENT);
        var version=json(submit(id,rev).andExpect(status().isOk()));String versionId=version.path("id").asText();
        assertThat(json(submit(id,rev)).path("id").asText()).isEqualTo(versionId);
        call(get(DRAFT)).andExpect(jsonPath("$.editable").value(false));
        upload("features",rev).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REPORT_PENDING_REVIEW"));
        as(get("/api/v1/files/"+pdf),TEACHER,"TEACHER").andExpect(status().isOk());
        as(get("/api/v1/files/"+pdf),other,"STUDENT").andExpect(status().isNotFound());
        as(get(BASE+"/versions/"+versionId),other,"STUDENT").andExpect(status().isNotFound());
        call(post(BASE+"/versions/"+versionId+"/withdraw")).andExpect(jsonPath("$.status").value("WITHDRAWN"));
        call(get(DRAFT)).andExpect(jsonPath("$.editable").value(true));
        // Withdrawing and resubmitting unchanged content creates a new formal version using immutable files.
        var v2=json(submit(id,rev).andExpect(status().isOk()));assertThat(v2.path("number").asInt()).isEqualTo(2);
        String approvedId = v2.path("id").asText();
        decide(versionId, TEACHER, "APPROVED", "报告内容完整").andExpect(status().isConflict());
        decide(approvedId, TEACHER, "APPROVED", "报告内容完整").andExpect(status().isOk());
        call(get(BASE+"/versions")).andExpect(jsonPath("$.total").value(2));
        call(get(BASE+"/overview")).andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.effectiveVersion.id").value(approvedId))
                .andExpect(jsonPath("$.latestReviewedVersion.reviewComment").value("报告内容完整"));
        call(post(BASE+"/versions/"+approvedId+"/withdraw")).andExpect(status().isConflict());
        jdbc.update("UPDATE student_profile SET advisor_id=NULL WHERE user_id=?",STUDENT);
        as(get("/api/v1/files/"+pdf),TEACHER,"TEACHER").andExpect(status().isNotFound());
        call(get(BASE+"/versions/"+versionId)).andExpect(jsonPath("$.snapshot.data.basicInfo.supervisor").value("演示导师"));
        jdbc.update("UPDATE student_profile SET advisor_id=? WHERE user_id=?",TEACHER,STUDENT);
    }
    @Test void reviewCycleKeepsHistoricalFilesAndNotifiesOnlyTheRightAccount() throws Exception {
        prepare();
        long revision = revision();
        String firstJob = generate(revision).path("id").asText();
        worker(soffice()).receive(firstJob);
        var first = json(submit(firstJob, revision).andExpect(status().isOk())
                .andExpect(jsonPath("$.submittedAdvisorId").value(TEACHER.toString()))
                .andExpect(jsonPath("$.courseFileId").isString()));
        String firstId = first.path("id").asText();
        String firstPdf = first.path("pdfFileId").asText();
        submit(firstJob, revision).andExpect(jsonPath("$.id").value(firstId));
        as(get(TASKS), TEACHER, "TEACHER").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(firstId));
        as(get(TASKS + "/" + firstId), TEACHER, "TEACHER").andExpect(jsonPath("$.version.pdfFileId").value(firstPdf));
        call(get(TASKS)).andExpect(status().isForbidden());

        UUID newAdvisor = UUID.randomUUID();
        UUID admin = jdbc.queryForObject("SELECT id FROM app_user WHERE login_name='admin'", UUID.class);
        jdbc.update("INSERT INTO app_user(id,login_name,name,role) VALUES (?,?,?,'TEACHER')",
                newAdvisor, "T" + newAdvisor.toString().substring(0, 10), "新指导老师");
        as(get(TASKS + "/" + firstId), newAdvisor, "TEACHER").andExpect(status().isNotFound());

        await().untilAsserted(() -> as(get(NOTIFICATIONS), TEACHER, "TEACHER")
                .andExpect(jsonPath("$.unreadCount").value(1)));
        var original = json(as(get(NOTIFICATIONS), TEACHER, "TEACHER"));
        String notificationId = original.at("/items/0/id").asText();
        call(patch(NOTIFICATIONS + "/" + notificationId + "/read")).andExpect(status().isNotFound());
        as(patch(NOTIFICATIONS + "/" + notificationId + "/read"), TEACHER, "TEACHER").andExpect(status().isNoContent());
        as(patch(NOTIFICATIONS + "/" + notificationId + "/read"), TEACHER, "TEACHER").andExpect(status().isNoContent());
        as(get(NOTIFICATIONS), TEACHER, "TEACHER").andExpect(jsonPath("$.unreadCount").value(0));
        as(get(TASKS), TEACHER, "TEACHER").andExpect(jsonPath("$.total").value(1));

        as(put("/api/v1/admin/students/" + STUDENT + "/advisor")
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of("advisorId", newAdvisor))),
                admin, "ADMIN").andExpect(status().isOk());
        as(get(TASKS + "/" + firstId), TEACHER, "TEACHER").andExpect(status().isNotFound());
        as(get("/api/v1/files/" + firstPdf), TEACHER, "TEACHER").andExpect(status().isNotFound());
        decide(firstId, TEACHER, "APPROVED", "无权审核").andExpect(status().isNotFound());
        await().untilAsserted(() -> as(get(NOTIFICATIONS), newAdvisor, "TEACHER")
                .andExpect(jsonPath("$.unreadCount").value(1)));
        decide(firstId, newAdvisor, "CHANGES_REQUESTED", "   ").andExpect(status().isUnprocessableEntity());
        decide(firstId, newAdvisor, "CHANGES_REQUESTED", "改".repeat(1001)).andExpect(status().isUnprocessableEntity());
        decide(firstId, newAdvisor, "UNKNOWN", "请补充").andExpect(status().isUnprocessableEntity());
        decide(firstId, newAdvisor, "CHANGES_REQUESTED", "请补充研究目标")
                .andExpect(status().isOk()).andExpect(jsonPath("$.version.reviewerId").value(newAdvisor.toString()));
        decide(firstId, newAdvisor, "APPROVED", "重复").andExpect(status().isConflict());
        call(post(BASE + "/versions/" + firstId + "/withdraw")).andExpect(status().isConflict());
        call(get(DRAFT)).andExpect(jsonPath("$.editable").value(true));
        call(get(BASE + "/overview")).andExpect(jsonPath("$.latestReviewedVersion.reviewComment").value("请补充研究目标"));
        await().untilAsserted(() -> call(get(NOTIFICATIONS)).andExpect(jsonPath("$.unreadCount").value(1))
                .andExpect(jsonPath("$.items[0].targetId").value(firstId)));

        call(patch(DRAFT + "/basic-info").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("expectedRevision", revision, "topic", "已修改研究目标",
                        "reportDate", "2026-12-17")))).andExpect(status().isOk());
        String courses = preview(excel(new String[][]{{"新版课程", "1.5", "良好"}})).path("previewId").asText();
        confirm(courses, revision()).andExpect(status().isOk());
        long newRevision = revision();
        String secondJob = generate(newRevision).path("id").asText();
        worker(soffice()).receive(secondJob);
        var second = json(submit(secondJob, newRevision).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceVersionId").value(firstId))
                .andExpect(jsonPath("$.submittedAdvisorId").value(newAdvisor.toString())));
        assertThat(second.path("courseFileId")).isNotEqualTo(first.path("courseFileId"));
        String secondId = second.path("id").asText();
        decide(secondId, newAdvisor, "APPROVED", "修改通过").andExpect(status().isOk());
        call(get(BASE + "/overview")).andExpect(jsonPath("$.progress").value("ADVISOR_APPROVED_AWAITING_BOOKING"))
                .andExpect(jsonPath("$.effectiveVersion.id").value(secondId));
        call(get(BASE + "/versions/" + firstId)).andExpect(jsonPath("$.pdfFileId").value(firstPdf))
                .andExpect(jsonPath("$.snapshot.data.basicInfo.topic").value("真实报告生成测试"))
                .andExpect(jsonPath("$.reviewComment").value("请补充研究目标"))
                .andExpect(jsonPath("$.submittedAdvisorId").value(TEACHER.toString()))
                .andExpect(jsonPath("$.courseFileId").value(first.path("courseFileId").asText()));
        as(get(TASKS + "?state=PROCESSED&size=1"), newAdvisor, "TEACHER").andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items.length()").value(1));
        as(get("/api/v1/admin/students/" + STUDENT + "/progress"), admin, "ADMIN")
                .andExpect(jsonPath("$.versions.total").value(2)).andExpect(jsonPath("$.effectiveVersionId").value(secondId));
        await().untilAsserted(() -> call(get(NOTIFICATIONS + "?size=1")).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items.length()").value(1)).andExpect(jsonPath("$.unreadCount").value(2)));
        call(post(NOTIFICATIONS + "/read-all")).andExpect(status().isNoContent());
        call(get(NOTIFICATIONS)).andExpect(jsonPath("$.unreadCount").value(0));

        call(patch(DRAFT + "/basic-info").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("expectedRevision", newRevision, "topic", "第三版草稿",
                        "reportDate", "2026-12-17")))).andExpect(status().isOk());
        long thirdRevision = revision();
        String thirdJob = generate(thirdRevision).path("id").asText();
        worker(soffice()).receive(thirdJob);
        var third = json(submit(thirdJob, thirdRevision).andExpect(status().isOk()));
        call(get(BASE + "/overview")).andExpect(jsonPath("$.status").value("PENDING_REVIEW"))
                .andExpect(jsonPath("$.effectiveVersion.id").value(secondId));
        String thirdId = third.path("id").asText();
        call(post(BASE + "/versions/" + thirdId + "/withdraw")).andExpect(status().isOk());
        call(get(BASE + "/overview")).andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.effectiveVersion.id").value(secondId));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_outbox WHERE target_id = ?",
                Integer.class, UUID.fromString(thirdId))).isEqualTo(1);
    }

    @Test void withdrawalAndDecisionCanOnlyCloseAnOpenVersionOnce() throws Exception {
        prepare();
        long revision = revision();
        String jobId = generate(revision).path("id").asText();
        worker(soffice()).receive(jobId);
        String id = json(submit(jobId, revision).andExpect(status().isOk())).path("id").asText();
        var gate = new CountDownLatch(1);
        var withdraw = CompletableFuture.supplyAsync(() -> race(gate, post(BASE + "/versions/" + id + "/withdraw"), STUDENT, "STUDENT"));
        var decision = CompletableFuture.supplyAsync(() -> race(gate, decisionRequest(id, "APPROVED", "通过"), TEACHER, "TEACHER"));
        gate.countDown();
        assertThat(List.of(withdraw.get(10, TimeUnit.SECONDS), decision.get(10, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM report_event WHERE version_id = ? AND action IN ('REPORT_REVIEWED', 'REPORT_WITHDRAWN')
                """, Integer.class, UUID.fromString(id))).isEqualTo(1);
    }

    private int race(CountDownLatch gate, MockHttpServletRequestBuilder request, UUID user, String role) {
        try {
            gate.await();
            return as(request, user, role).andReturn().getResponse().getStatus();
        } catch (Exception error) {
            throw new CompletionException(error);
        }
    }

    private ResultActions decide(String versionId, UUID advisorId, String decision, String comment) throws Exception {
        return as(decisionRequest(versionId, decision, comment), advisorId, "TEACHER");
    }

    private MockHttpServletRequestBuilder decisionRequest(String versionId, String decision, String comment) {
        return post(TASKS + "/" + versionId + "/decision").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.createObjectNode().put("decision", decision).put("comment", comment).toString());
    }

    @Test void temporaryFailureRetryAndExpiredLeaseRecoveryAreBounded()throws Exception{
        prepare();String id=generate(revision()).path("id").asText();
        worker("/missing/paperly-soffice").receive(id);
        call(get("/api/v1/document-jobs/"+id)).andExpect(jsonPath("$.status").value("RETRY_WAIT")).andExpect(jsonPath("$.attempts").value(1));
        worker(soffice()).receive(id);
        assertThat(jdbc.queryForObject("SELECT next_publish_at = available_at FROM document_dispatch JOIN document_job ON id = job_id WHERE id = ?",
                Boolean.class, UUID.fromString(id))).isTrue();
        jdbc.update("UPDATE document_job SET status='RUNNING',lease_until=clock_timestamp()-interval '1 second',lease_token=?,attempts=3 WHERE id=?",UUID.randomUUID(),UUID.fromString(id));
        worker(soffice()).recover();
        call(get("/api/v1/document-jobs/"+id)).andExpect(jsonPath("$.status").value("FAILED"));
        assertThat(generate(revision()).path("id").asText()).isNotEqualTo(id);
    }

    @Test void failedPublicationRollsBackBothReferencesAndLeavesObjectsForCleanup() throws Exception {
        prepare();
        String id = generate(revision()).path("id").asText();
        UUID jobId = UUID.fromString(id);
        jdbc.execute("""
                CREATE FUNCTION reject_document_completion() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'Simulated failure committing document result'; END;
                $$
                """);
        jdbc.execute("""
                CREATE TRIGGER reject_document_completion BEFORE UPDATE ON document_job
                FOR EACH ROW WHEN (NEW.status = 'SUCCEEDED') EXECUTE FUNCTION reject_document_completion()
                """);
        try {
            worker(soffice()).receive(id);
        } finally {
            jdbc.execute("DROP TRIGGER reject_document_completion ON document_job");
            jdbc.execute("DROP FUNCTION reject_document_completion()");
        }
        call(get("/api/v1/document-jobs/" + id)).andExpect(jsonPath("$.status").value("RETRY_WAIT"))
                .andExpect(jsonPath("$.wordFileId").isEmpty()).andExpect(jsonPath("$.pdfFileId").isEmpty());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM report_file WHERE owner_id = ? AND kind IN ('DOCX','PDF')",
                Integer.class, STUDENT)).isZero();
        var keys = jdbc.queryForList("SELECT object_key FROM document_output_upload WHERE job_id = ?", UUID.class, jobId);
        assertThat(keys).hasSize(2);
        for (UUID key : keys) assertThat(privateStorage.size(key.toString())).isPositive();
        jdbc.update("UPDATE document_output_upload SET cleanup_after = clock_timestamp() WHERE job_id = ?", jobId);
        worker(soffice()).cleanUnpublishedOutputs();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM document_output_upload WHERE job_id = ?", Integer.class, jobId)).isZero();
        for (UUID key : keys) assertThatThrownBy(() -> privateStorage.size(key.toString())).isInstanceOf(Exception.class);
    }

    @Test void aStagedObjectReservedForCleanupCannotBecomeAResult() throws Exception {
        prepare();
        String id = generate(revision()).path("id").asText();
        var outputFiles = spy(files);
        doAnswer(call -> {
            Object uploaded = call.callRealMethod();
            jdbc.update("UPDATE document_output_upload SET discarding = true WHERE object_key = ?", call.getArgument(3, UUID.class));
            return uploaded;
        }).when(outputFiles).stageOutput(any(Path.class), eq("PDF"), anyString(), any(UUID.class));
        var worker = new DocumentWorker(jdbc, transactions, jobs, new DocumentOutbox(jdbc), outputFiles,
                mapper, "target/test-worker", soffice(), 120, 180, 20);
        worker.receive(id);
        call(get("/api/v1/document-jobs/" + id)).andExpect(jsonPath("$.status").value("RETRY_WAIT"))
                .andExpect(jsonPath("$.wordFileId").isEmpty()).andExpect(jsonPath("$.pdfFileId").isEmpty());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM document_output_upload WHERE job_id = ?",
                Integer.class, UUID.fromString(id))).isEqualTo(2);
    }
    @Test void identityAndTemplateChangesInvalidateGeneratedInputAndTemplateEndpointsAreProtected()throws Exception{
        prepare();String id=generate(revision()).path("id").asText();
        jdbc.update("UPDATE app_user SET name='更新的学生姓名' WHERE id=?",STUDENT);
        call(get("/api/v1/document-jobs/"+id)).andExpect(jsonPath("$.stale").value(true));
        jdbc.update("UPDATE app_user SET name='演示学生' WHERE id=?",STUDENT);
        call(get("/api/v1/admin/report-template")).andExpect(status().isForbidden());
        UUID admin=jdbc.queryForObject("SELECT id FROM app_user WHERE login_name='admin'",UUID.class);
        var template=json(as(get("/api/v1/admin/report-template"),admin,"ADMIN").andExpect(status().isOk()));
        var raw=Files.readAllBytes(Path.of("../word模版.docx"));
        as(multipart("/api/v1/admin/report-template").file(new MockMultipartFile("file","学校模板.docx","application/octet-stream",raw)).with(r->{r.setMethod("PUT");return r;}),admin,"ADMIN").andExpect(status().isOk());
        call(get("/api/v1/document-jobs/"+id)).andExpect(jsonPath("$.stale").value(true));
        as(get("/api/v1/files/"+template.path("id").asText()),admin,"ADMIN").andExpect(status().isOk());
    }
    @Test void generatorUpdateInvalidatesCachedJobsWithoutChangingSubmittedHistory()throws Exception{
        prepare();long revision=revision();String id=generate(revision).path("id").asText();
        var snapshot=mapper.readTree(jdbc.queryForObject("SELECT input_json::text FROM document_job WHERE id=?",String.class,UUID.fromString(id)));
        ((com.fasterxml.jackson.databind.node.ObjectNode)snapshot).remove("generatorVersion");
        var legacy=jobs.decode(mapper.writeValueAsString(snapshot));
        assertThat(jobs.encode(legacy)).doesNotContain("generatorVersion");
        jdbc.update("UPDATE document_job SET input_json=?::jsonb,input_hash=? WHERE id=?",jobs.encode(legacy),jobs.hash(legacy),UUID.fromString(id));
        call(get("/api/v1/document-jobs/"+id)).andExpect(jsonPath("$.stale").value(true));
        worker(soffice()).receive(id);
        call(get("/api/v1/document-jobs/"+id)).andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.errorCode").value("GENERATOR_VERSION_CHANGED"));
        assertThat(generate(revision).path("id").asText()).isNotEqualTo(id);
    }
    private void prepare()throws Exception{
        jdbc.update("UPDATE student_profile SET advisor_id=? WHERE user_id=?",TEACHER,STUDENT);
        call(patch(DRAFT+"/basic-info").contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":0,\"topic\":\"真实报告生成测试\",\"reportDate\":\"2026-12-17\"}")).andExpect(status().isOk());
        String p=preview(excel(new String[][]{{"软件工程","2","优秀"}})).path("previewId").asText();confirm(p,1).andExpect(status().isOk());
        call(put(DRAFT+"/plan").contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":2,\"plans\":[{\"startDate\":\"2026-12-17\",\"endDate\":\"2027-01-01\",\"work\":\"研究和开发\",\"outcome\":\"完整系统\"}]}")).andExpect(status().isOk());
        int r=3;for(String s:cn.paperly.documents.ReportData.SECTION_KEYS)upload(s,r++).andExpect(status().isOk());
    }
    private DocumentWorker worker(String office){return new DocumentWorker(jdbc, transactions, jobs, new DocumentOutbox(jdbc), files, mapper, "target/test-worker", office, 120, 180, 20);}
    private String soffice(){String mac="/Applications/LibreOffice.app/Contents/MacOS/soffice";return System.getenv().getOrDefault("PAPERLY_SOFFICE",Files.exists(Path.of(mac))?mac:"soffice");}
    private long revision()throws Exception{return json(call(get(DRAFT))).path("revision").asLong();}
    private JsonNode generate(long rev)throws Exception{return json(call(post(DRAFT+"/document-jobs").contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":"+rev+"}")).andExpect(status().isOk()));}
    private ResultActions submit(String id,long rev)throws Exception{return call(post(DRAFT+"/submit").contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":"+rev+",\"jobId\":\""+id+"\"}"));}
    private ResultActions upload(String section,long rev)throws Exception{return call(multipart(DRAFT+"/sections/"+section).file(word(section)).param("expectedRevision",String.valueOf(rev)).with(r->{r.setMethod("PUT");return r;}));}
    private MockMultipartFile word(String section)throws Exception{return new MockMultipartFile("file",section+".docx","application/octet-stream",Files.readAllBytes(Path.of("../examples/sections/"+section+".docx")));}
    private ResultActions confirm(String id,long rev)throws Exception{return call(post(DRAFT+"/courses/confirm").contentType(MediaType.APPLICATION_JSON).content("{\"previewId\":\""+id+"\",\"expectedRevision\":"+rev+"}"));}
    private JsonNode preview(byte[] bytes)throws Exception{return json(call(multipart(DRAFT+"/courses/preview").file(new MockMultipartFile("file","courses.xlsx","application/octet-stream",bytes))).andExpect(status().isOk()));}
    private byte[] excel(String[][] values)throws Exception{try(var book=new XSSFWorkbook();var out=new ByteArrayOutputStream()){var sheet=book.createSheet("课程");var h=sheet.createRow(0);String[] cols={"课程名称","学分","成绩"};for(int i=0;i<3;i++)h.createCell(i).setCellValue(cols[i]);for(int r=0;r<values.length;r++){var row=sheet.createRow(r+1);for(int c=0;c<3;c++)row.createCell(c).setCellValue(values[r][c]);}book.write(out);return out.toByteArray();}}
    private JsonNode json(ResultActions result)throws Exception{return mapper.readTree(result.andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));}
    private ResultActions call(MockHttpServletRequestBuilder req)throws Exception{return as(req,STUDENT,"STUDENT");}
    private ResultActions as(MockHttpServletRequestBuilder req,UUID id,String role)throws Exception{var principal=new UserPrincipal(id,"login","用户",role,0);var auth=UsernamePasswordAuthenticationToken.authenticated(principal,null,List.of(new SimpleGrantedAuthority("ROLE_"+role)));return mvc.perform(req.with(authentication(auth)).with(csrf()));}
}
