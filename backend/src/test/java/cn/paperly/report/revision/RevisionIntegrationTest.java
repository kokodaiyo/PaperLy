package cn.paperly.report.revision;

import cn.paperly.PaperlyApplication;
import cn.paperly.files.ReportFiles;
import cn.paperly.identity.UserPrincipal;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(classes=PaperlyApplication.class,properties={"paperly.revision.enabled=true","paperly.revision.worker-enabled=true",
        "paperly.revision.dispatch-ms=100","paperly.summary.api-key=synthetic","paperly.defense.poll-ms=3600000"})
class RevisionIntegrationTest {
    @Container @ServiceConnection static PostgreSQLContainer<?> db=new PostgreSQLContainer<>("postgres:17-alpine");
    @Container static GenericContainer<?> mq=new GenericContainer<>("rabbitmq:4.1-management-alpine").withExposedPorts(5672)
            .withEnv("RABBITMQ_DEFAULT_USER","tester").withEnv("RABBITMQ_DEFAULT_PASS","tester");
    static HttpServer gateway;
    static final AtomicInteger calls=new AtomicInteger();
    static final AtomicBoolean failAssessment=new AtomicBoolean(true);
    @DynamicPropertySource static void setup(DynamicPropertyRegistry r) throws Exception {
        var mapper=new ObjectMapper();
        gateway=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        gateway.createContext("/v1/chat/completions",ex->{
            try (ex) {
                var prompt=mapper.readTree(ex.getRequestBody()).path("messages").get(0).path("content").asText();
                calls.incrementAndGet();
                boolean split = prompt.contains("noActionSourceIds");
                if (!split && failAssessment.getAndSet(false)) {
                    ex.sendResponseHeaders(429, -1);
                    return;
                }
                Object answer=split ?
                    Map.of("requirements",List.of(Map.of("sourceId","advisor","quote","修改课题名称","requirement","修改课题名称")),"noActionSourceIds",List.of()) :
                    Map.of("assessments",List.of(Map.of("requirementId","R1","status","IMPLEMENTED","reason","新版课题名称增加了应用场景。",
                        "oldRefs",List.of("v1/topic"),"newRefs",List.of("v3/topic"))));
                byte[] bytes=mapper.writeValueAsBytes(Map.of("id","fixture","model","fixture","choices",List.of(Map.of("index",0,"finish_reason","stop",
                    "message",Map.of("role","assistant","content",mapper.writeValueAsString(answer)))),"usage",Map.of("prompt_tokens",40,"completion_tokens",20,"total_tokens",60)));
                ex.getResponseHeaders().set("Content-Type","application/json");
                ex.sendResponseHeaders(200,bytes.length);ex.getResponseBody().write(bytes);
            }
        });
        gateway.start();
        r.add("paperly.summary.base-url",()->"http://127.0.0.1:"+gateway.getAddress().getPort()+"/v1");
        r.add("spring.rabbitmq.host",mq::getHost);r.add("spring.rabbitmq.port",()->mq.getMappedPort(5672));
        r.add("spring.rabbitmq.username",()->"tester");r.add("spring.rabbitmq.password",()->"tester");
    }
    @AfterAll static void close() { if(gateway!=null) gateway.stop(0); }
    @Autowired RevisionJobs jobs;
    @Autowired RevisionContext contexts;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ReportFiles files;
    @Autowired PlatformTransactionManager transactions;
    private record Fixture(UUID student, UUID teacher, UUID report, UUID draft, UUID word) {}

    private Fixture fixture() throws Exception {
        UUID student=UUID.randomUUID(), teacher=UUID.randomUUID(), report=UUID.randomUUID(), draft=UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id,login_name,name,role) VALUES (?,?,'测试生','STUDENT'),(?,?,'测试师','TEACHER')",student,"S"+student.toString().substring(0,12),teacher,"T"+teacher.toString().substring(0,12));
        jdbc.update("INSERT INTO student_profile(user_id,college,major,class_name,advisor_id) VALUES (?,'学院','专业','班级',?)",student,teacher);
        jdbc.update("INSERT INTO student_report(id,student_id) VALUES (?,?)",report,student);
        jdbc.update("INSERT INTO report_draft(id,report_id) VALUES (?,?)",draft,report);
        UUID word=files.save(Path.of(System.getProperty("paperly.report.initial-template")),student,"DOCX","合成稿.docx").id();
        return new Fixture(student, teacher, report, draft, word);
    }

    private UUID version(Fixture f, int number, String topic, String state, UUID previous) {
        UUID job = UUID.randomUUID(), version = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO document_job(id,draft_id,owner_id,revision,input_json,input_hash,status,word_file_id,pdf_file_id)
                VALUES (?,?,?,?,'{}',repeat('0',64),'SUCCEEDED',?,?)
                """, job, f.draft(), f.student(), number, f.word(), f.word());
        jdbc.update("""
                INSERT INTO report_version(id,report_id,number,job_id,snapshot,word_file_id,pdf_file_id,lifecycle,source_version_id,withdrawn_at)
                VALUES (?,?,?,?,jsonb_build_object('data',jsonb_build_object('basicInfo',jsonb_build_object('topic',?::text))),
                        ?,?,?,?,CASE WHEN ? THEN now() END)
                """, version, f.report(), number, job, topic, f.word(), f.word(), state, previous, "WITHDRAWN".equals(state));
        return version;
    }

    @Test void submittedVersionsReachWorkerAndVerifiedCitationsAreReused() throws Exception {
        var f = fixture();
        UUID first = version(f, 1, "预约平台", "REVIEWED", null);
        jdbc.update("INSERT INTO report_review VALUES (?,'PRE_DEFENSE','CHANGES_REQUESTED',?,'修改课题名称',now())",first,f.teacher());
        UUID withdrawn = version(f, 2, "校内预约平台", "WITHDRAWN", first);
        UUID task = version(f, 3, "校园设备预约平台", "OPEN", withdrawn);
        String path = "/api/v1/advisor/tasks/" + task + "/revision-check";
        UUID unrelated = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id,login_name,name,role) VALUES (?,?,'其他评委','TEACHER')",
                unrelated, unrelated.toString().substring(0, 16));
        mvc.perform(as(post(path), unrelated, "TEACHER")).andExpect(status().isNotFound());
        mvc.perform(as(get(path), f.student(), "STUDENT")).andExpect(status().isForbidden());
        mvc.perform(as(get(path), f.teacher(), "TEACHER")).andExpect(jsonPath("$.status").value("NOT_REQUESTED"));
        mvc.perform(as(post(path), f.teacher(), "TEACHER")).andExpect(status().isAccepted());
        mvc.perform(as(post(path), f.teacher(), "TEACHER")).andExpect(status().isAccepted());
        await().atMost(Duration.ofSeconds(35)).untilAsserted(()->{
            var view=jobs.access(task,f.teacher(),false);
            assertThat(view.status()).as("stage=%s code=%s",view.stage(),view.errorCode()).isEqualTo("SUCCEEDED");
            assertThat(view.items().at("/0/status").asText()).isEqualTo("IMPLEMENTED");
            assertThat(view.items().at("/0/after/0/text").asText()).isEqualTo("校园设备预约平台");
            assertThat(view.diff().at("/0/baseVersion").asInt()).isOne();
        });
        mvc.perform(as(post(path), f.teacher(), "TEACHER")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCEEDED"));
        assertThat(calls.get()).isEqualTo(3);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM report_revision_check_attempt a JOIN report_revision_check j ON j.id=a.check_id
                WHERE j.target_id=?
                """, Integer.class, task)).isEqualTo(2);
        jdbc.update("UPDATE report_version SET lifecycle='WITHDRAWN',withdrawn_at=now() WHERE id=?",task);
        mvc.perform(as(get(path), f.teacher(), "TEACHER")).andExpect(jsonPath("$.status").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.diff").isEmpty());
    }

    @Test void correctionInvalidatesThePublicationAndLaterAcceptanceKeepsItsTwoBaselines() throws Exception {
        var f = fixture();
        UUID original = version(f, 1, "答辩原稿", "REVIEWED", null);
        UUID previous = version(f, 2, "上次验收稿", "REVIEWED", original);
        UUID task = version(f, 3, "新版验收稿", "OPEN", previous);
        UUID group = UUID.randomUUID(), session = UUID.randomUUID(), round = UUID.randomUUID(), publication = UUID.randomUUID();
        jdbc.update("""
                WITH g AS (INSERT INTO defense_group(id,name,leader_id) VALUES (?, ?, ?) RETURNING id)
                INSERT INTO defense_group_member(group_id,teacher_id) SELECT id,? FROM g
                """, group, "测试答辩组", f.teacher(), f.teacher());
        jdbc.update("""
                INSERT INTO defense_session(id,group_id,starts_at,ends_at,location,booking_opens_at,booking_closes_at,state)
                VALUES (?,?,now()-interval '2 hours',now()-interval '1 hour','测试',now()-interval '2 days',now()-interval '3 hours','ENDED')
                """, session, group);
        jdbc.update("""
                INSERT INTO defense_session_assignment(id,session_id,student_id,expected_round,seat_number,state,source,created_by)
                VALUES (?,?,?,1,1,'USED','STUDENT',?)
                """, round, session, f.student(), f.student());
        jdbc.update("""
                INSERT INTO defense_round(id,assignment_id,student_id,session_id,number,locked_report_version_id,state,locked_group_name)
                VALUES (?,?,?,?,1,?,'AWAITING_RESULT','测试答辩组')
                """, round, round, f.student(), session, original);
        jdbc.update("INSERT INTO defense_round_teacher(round_id,teacher_id,leader) VALUES (?,?,true)", round, f.teacher());
        jdbc.update("""
                INSERT INTO defense_result_publication(id,round_id,revision,outcome,final_score,group_opinion,group_name,published_by)
                VALUES (?,?,1,'PASS_WITH_REVISION',80,'补充实验','测试答辩组',?)
                """, publication, round, f.teacher());
        jdbc.update("""
                INSERT INTO defense_publication_score(publication_id,round_id,teacher_id,teacher_name,score,comment,leader)
                VALUES (?,?,?,'测试师',80,'完善数据来源',true)
                """, publication, round, f.teacher());
        jdbc.update("UPDATE defense_round SET current_publication_id=?,state='PUBLISHED' WHERE id=?", publication, round);
        jdbc.update("UPDATE report_version SET source_defense_round_id=?,source_publication_id=?,task_type='POST_DEFENSE' WHERE id IN (?,?)",
                round,publication,previous,task);
        jdbc.update("INSERT INTO report_review VALUES (?,'POST_DEFENSE','CHANGES_REQUESTED',?,'补全测试环境配置',now())",
                previous, f.teacher());
        var input = contexts.resolve(task, f.teacher());
        assertThat(input.bases()).extracting(RevisionContext.Version::id).containsExactly(previous, original);
        assertThat(input.sources()).extracting(RevisionContext.Source::text)
                .containsExactly("补全测试环境配置", "补充实验", "完善数据来源");
        jdbc.update("UPDATE defense_round SET current_publication_id=NULL,state='CORRECTING' WHERE id=?", round);
        assertThat(contexts.resolve(task, f.teacher())).isNull();
    }

    @Test void anExpiredWorkerCannotOverwriteTheRecoveredJob() throws Exception {
        var f = fixture();
        UUID first = version(f, 1, "旧稿", "REVIEWED", null);
        UUID target = version(f, 2, "新版报告", "OPEN", first);
        jdbc.update("INSERT INTO report_review VALUES (?,'PRE_DEFENSE','CHANGES_REQUESTED',?,'修改课题名称',now())",
                first, f.teacher());
        var tx = new TransactionTemplate(transactions);
        var oldClaim = tx.execute(status -> {
            jobs.access(target, f.teacher(), true);
            UUID id = jdbc.queryForObject("SELECT id FROM report_revision_check WHERE target_id=?", UUID.class, target);
            return jobs.claim(id);
        });
        assertThat(oldClaim).isNotNull();
        jobs.checkpoint(oldClaim, "ASSESSING", List.of(), List.of(), null, false);
        var newClaim = tx.execute(status -> {
            jdbc.update("UPDATE report_revision_check SET lease_until=now()-interval '1 second' WHERE id=?", oldClaim.id());
            jobs.expire(target);
            return jobs.claim(oldClaim.id());
        });
        assertThat(newClaim).isNotNull();
        assertThat(newClaim.token()).isNotEqualTo(oldClaim.token());
        assertThat(newClaim.requirements()).isEmpty();
        assertThatThrownBy(() -> jobs.checkpoint(oldClaim, "COMPLETED", null, null, List.of(), true))
                .isInstanceOf(RevisionJobs.Inactive.class);
        jobs.checkpoint(newClaim, "COMPLETED", null, null, List.of(), true);
        assertThat(jobs.access(target, f.teacher(), false).status()).isEqualTo("SUCCEEDED");
    }

    private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, UUID id, String role) {
        var principal = new UserPrincipal(id, "login", "测试账号", role, 0);
        var auth = UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
        return request.with(authentication(auth)).with(csrf());
    }
}
