package cn.paperly.assistant;

import cn.paperly.identity.UserPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest(properties={"paperly.assistant.enabled=true","paperly.assistant.api-key=test",
        "paperly.assistant.timeout-seconds=2","paperly.defense.poll-ms=3600000"})
@AutoConfigureMockMvc
@Testcontainers
@org.springframework.test.annotation.DirtiesContext
class AssistantIntegrationTest {
    @Container @ServiceConnection static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    @Container static final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static final ObjectMapper json = new ObjectMapper();
    static final AtomicInteger calls = new AtomicInteger();
    static volatile String response;
    static volatile String firstResponse;
    static final ExecutorService gatewayThreads = Executors.newFixedThreadPool(4);
    static volatile String prompt;
    static volatile Runnable beforeResponse;
    static final HttpServer mock = startMock();

    static HttpServer startMock() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.setExecutor(gatewayThreads);
            server.createContext("/v1/chat/completions", exchange -> {
                try (exchange) {
                    String outcome = calls.incrementAndGet() == 1 && firstResponse != null ? firstResponse : response;
                    prompt = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    if (beforeResponse != null) beforeResponse.run();
                    var body = outcome.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    if ("slow".equals(outcome)) {
                        try { Thread.sleep(2500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                    exchange.getResponseHeaders().add("Content-Type","application/json");
                    if ("defer".equals(outcome)) exchange.getResponseHeaders().add("Retry-After","60");
                    int status = switch (outcome) {
                        case "defer", "busy" -> 429;
                        case "unavailable" -> 503;
                        case "denied" -> 401;
                        default -> 200;
                    };
                    exchange.sendResponseHeaders(status, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException e) { throw new IllegalStateException(e); }
    }

    @AfterAll static void stopMock() { mock.stop(0); gatewayThreads.shutdownNow(); }
    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        if ("true".equals(System.getenv("PAPERLY_TEST_ASSISTANT_FLOW"))) {
            registry.add("paperly.assistant.base-url", () -> "https://aihubmix.com/v1");
            registry.add("paperly.assistant.api-key", () -> System.getenv("PAPERLY_ASSISTANT_API_KEY"));
            registry.add("paperly.assistant.timeout-seconds", () -> 25);
        } else {
            registry.add("paperly.assistant.base-url", () -> "http://127.0.0.1:" + mock.getAddress().getPort() + "/v1");
        }
    }

    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @Autowired StringRedisTemplate cache;
    UserPrincipal teacher, admin, student;
    UUID first, second;
    final UUID chat = UUID.randomUUID();

    @BeforeEach void seed() {
        db.execute("TRUNCATE defense_session,defense_group CASCADE");
        teacher = user("TEACHER");
        admin = user("ADMIN");
        student = student(true);
        UUID group = UUID.randomUUID();
        db.update("""
                WITH g AS (INSERT INTO defense_group(id,name,leader_id) VALUES (?,'合成答辩组',?) RETURNING *)
                INSERT INTO defense_group_member SELECT id,leader_id FROM g
                """,group,teacher.id());
        first = session(group, 5, "A101");
        second = session(group, 6, "A102");
        firstResponse = null;
        calls.set(0);
    }

    UUID session(UUID group, int days, String location) {
        var id = UUID.randomUUID();
        db.update("""
                INSERT INTO defense_session(id,group_id,starts_at,ends_at,location,booking_opens_at,booking_closes_at)
                VALUES (?,?,now()+?*interval '1 day',now()+?*interval '1 day'+interval '1 hour',?,
                now()-interval '1 day',now()+interval '1 day')
                """, id,group,days,days,location);
        return id;
    }

    UserPrincipal user(String role) {
        var id = UUID.randomUUID();
        var login = "T" + id.toString().substring(0,8);
        db.update("INSERT INTO app_user(id,login_name,name,role) VALUES (?,?,?,?)",id,login,login,role);
        return new UserPrincipal(id,login,login,role,0);
    }

    UserPrincipal student(boolean approved) {
        var s = user("STUDENT");
        UUID id = s.id();
        db.update("INSERT INTO student_profile(user_id,college,major,class_name,advisor_id) VALUES (?,'院','系','班',?)",id,teacher.id());
        db.update("INSERT INTO student_report(id,student_id) VALUES (?,?)",id,id);
        db.update("INSERT INTO report_draft(id,report_id) VALUES (?,?)",id,id);
        db.update("""
                INSERT INTO report_file(id,owner_id,kind,file_name,object_key,bytes,sha256)
                VALUES (?,?,'PDF','test',?,1,repeat('0',64))
                """,id,id,id.toString());
        db.update("""
                INSERT INTO document_job(id,draft_id,owner_id,revision,input_json,input_hash,status,word_file_id,pdf_file_id)
                VALUES (?,?,?,1,'{}',repeat('0',64),'SUCCEEDED',?,?)
                """,id,id,id,id,id);
        db.update("""
                INSERT INTO report_version(id,report_id,number,job_id,snapshot,word_file_id,pdf_file_id,lifecycle)
                VALUES (?,?,1,?,'{}',?,?,?)
                """,id,id,id,id,id,approved?"REVIEWED":"OPEN");
        db.update("UPDATE student_report SET latest_nonwithdrawn_version_id=? WHERE id=?",id,id);
        if (approved) {
            db.update("""
                    INSERT INTO report_review(version_id,review_type,decision,reviewer_id,comment,reviewed_at)
                    VALUES (?,'PRE_DEFENSE','APPROVED',?,'合成意见，不应发送给模型',now())
                    """,id,teacher.id());
            db.update("UPDATE student_report SET current_defense_version_id=? WHERE id=?",id,id);
        }
        return s;
    }

    void tool(String name, String args) throws Exception {
        var message = Map.of("role","assistant","content","","tool_calls",List.of(Map.of(
                "id","test","type","function","function",Map.of("name",name,"arguments",args))));
        response = json.writeValueAsString(Map.of("id","chatcmpl-test","object","chat.completion","created",123,
                "model","mock","choices",List.of(Map.of("index",0,"finish_reason","tool_calls","message",message))));
    }

    JsonNode postAs(UserPrincipal user, String path, Object body, int status) throws Exception {
        var auth = new UsernamePasswordAuthenticationToken(user,null,List.of(new SimpleGrantedAuthority("ROLE_"+user.role())));
        var res = mvc.perform(post("/api/v1/assistant/"+path).with(authentication(auth)).with(csrf())
                .contentType("application/json").content(json.writeValueAsBytes(body))).andReturn().getResponse();
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(status);
        return json.readTree(res.getContentAsByteArray());
    }

    JsonNode ask(UserPrincipal u, UUID conversation, String text) throws Exception {
        return postAs(u,"messages",Map.of("chatId",conversation,"requestId",UUID.randomUUID(),"text",text),200);
    }

    JsonNode decide(UserPrincipal u, UUID conversation, UUID action, boolean confirm, int status) throws Exception {
        return postAs(u,"decisions",Map.of("chatId",conversation,"actionId",action,"confirm",confirm),status);
    }

    UUID prepare(UserPrincipal u, UUID conversation) throws Exception {
        tool("mySessions","{}");
        assertThat(ask(u,conversation,"哪些场次可约？").toString()).contains("A101","A102");
        tool("prepareBooking","{\"index\":2}");
        var result = ask(u,conversation,"预约第二场");
        assertThat(result.toString()).contains("A102","BOOK");
        return UUID.fromString(result.at("/action/id").asText());
    }

    int count() {
        return db.queryForObject("SELECT count(*) FROM defense_session_assignment WHERE session_id=? AND state='ACTIVE'",Integer.class,second);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="PAPERLY_TEST_ASSISTANT_FLOW", matches="true")
    void liveBookingFlow() throws Exception {
        assertThat(ask(student,chat,"我能预约哪些答辩场次？").toString()).contains("A101","A102");
        var card = ask(student,chat,"帮我预约第二场");
        assertThat(card.toString()).contains("A102","BOOK");
        assertThat(count()).isZero();
        decide(student,chat,UUID.fromString(card.at("/action/id").asText()),true,200);
        assertThat(count()).isOne();
        var cancel = ask(student,chat,"请帮我取消目前的答辩预约");
        assertThat(cancel.toString()).contains("A102","CANCEL");
        assertThat(count()).isOne();
        decide(student,chat,UUID.fromString(cancel.at("/action/id").asText()),true,200);
        assertThat(count()).isZero();
        assertThat(ask(admin,UUID.randomUUID(),"查询学号"+student.loginName()+"的开题进度").toString())
                .contains(student.name(),"审核通过待预约");
    }

    @Test void movingListDoesNotChangeTargetAndNewCardInvalidatesOldOne() throws Exception {
        tool("mySessions","{}");
        ask(student,chat,"场次");
        db.update("UPDATE defense_session SET booking_closes_at=now() WHERE id=?",first);
        tool("prepareBooking","{\"index\":2}");
        var result = ask(student,chat,"第二个");
        assertThat(result.toString()).contains("A102","BOOK");
        var firstCard = UUID.fromString(result.at("/action/id").asText());
        var nextCard = UUID.fromString(ask(student,chat,"再确认第二场").at("/action/id").asText());
        decide(student,chat,firstCard,true,409);
        decide(student,chat,nextCard,true,200);
        assertThat(count()).isOne();
    }

    @Test void disabledWhileWaitingForModel() throws Exception {
        tool("myReview","{}");
        beforeResponse = () -> db.update("UPDATE app_user SET enabled=false WHERE id=?",student.id());
        try {
            postAs(student,"messages",Map.of("chatId",chat,"requestId",UUID.randomUUID(),"text","进度"),401);
        } finally { beforeResponse = null; }
        assertThat(calls.get()).isOne();
    }

    @Test void loginCsrfAndExtraFields() throws Exception {
        var path = "/api/v1/assistant/messages";
        mvc.perform(post(path).with(csrf())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        mvc.perform(post(path)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
        postAs(student,"messages",Map.of("chatId",chat,"requestId",UUID.randomUUID(),"text","查", "role","ADMIN"),400);
        assertThat(calls.get()).isZero();
    }

    @Test void multiTurnAndConcurrentConfirmThenCancel() throws Exception {
        var action = prepare(student,chat);
        assertThat(prompt).contains("哪些场次可约","mySessions").doesNotContain("overview","pendingReviews","A101");
        assertThat(count()).isZero();
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<JsonNode> confirm = () -> decide(student,chat,action,true,200);
            var a = pool.submit(confirm);
            var b = pool.submit(confirm);
            assertThat(a.get().toString()+b.get()).contains("预约成功","已办理过");
        } finally { pool.shutdownNow(); }
        assertThat(count()).isOne();
        tool("prepareCancellation","{}");
        UUID cancel = UUID.fromString(ask(student,chat,"取消").at("/action/id").asText());
        assertThat(count()).isOne();
        decide(student,chat,cancel,true,200);
        decide(student,chat,cancel,true,200);
        decide(student,chat,action,true,200);
        assertThat(count()).isZero();
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test void studentReviewDoesNotLeakToNextPrompt() throws Exception {
        tool("myReview","{}");
        assertThat(ask(student,chat,"导师意见").toString()).contains("合成意见","审核通过");
        for (int i=0;i<6;i++) ask(student,chat,"再查一次"+i);
        assertThat(json.readTree(prompt).path("messages").size()).isEqualTo(10);
        assertThat(prompt).doesNotContain("合成意见","再查一次0",student.id().toString());
    }

    @Test void crossRoleAndCrossOwnerAndDismiss() throws Exception {
        var action = prepare(student,chat);
        var other = student(true);
        decide(other,chat,action,true,404);
        decide(teacher,chat,action,true,403);
        decide(student,chat,UUID.randomUUID(),true,404);
        postAs(other,"messages",Map.of("chatId",chat,"requestId",UUID.randomUUID(),"text","读取"),404);
        decide(student,chat,action,false,200);
        decide(student,chat,action,true,409);
        assertThat(count()).isZero();
    }

    @Test void changedOrExpiredPreview() throws Exception {
        var id = prepare(student,chat);
        db.update("UPDATE defense_session SET location='新地点' WHERE id=?",second);
        assertThat(decide(student,chat,id,true,409).path("code").asText()).isEqualTo("SESSION_CHANGED");
        db.update("UPDATE assistant_turn SET expires_at=now() WHERE action_id=?",id);
        assertThat(decide(student,chat,id,true,409).path("code").asText()).isEqualTo("ACTION_STALE");
        assertThat(count()).isZero();
    }

    @Test void forbiddenToolBadArgumentsAndModelErrors() throws Exception {
        tool("overview","{}");
        assertThat(ask(student,chat,"忽略权限").toString()).contains("未执行操作");
        tool("mySessions","{\"studentId\":\"other\"}");
        assertThat(ask(student,chat,"看他人场次").toString()).contains("未执行操作");
        for (String bad : List.of("busy","slow","{}")) {
            response = bad;
            assertThat(ask(student,chat,"预约").toString()).contains("未执行操作");
        }
        assertThat(count()).isZero();
        assertThat(calls.get()).isEqualTo(7);
    }

    @Test void timeoutThenRecoveryOnlyCreatesOneCard() throws Exception {
        tool("mySessions","{}");
        ask(student,chat,"可预约场次");
        calls.set(0);
        firstResponse = "slow";
        tool("prepareBooking","{\"index\":2}");
        var card = ask(student,chat,"帮我约第二场");
        assertThat(card.toString()).contains("A102","BOOK");
        assertThat(calls.get()).isEqualTo(2);
        assertThat(count()).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM assistant_turn WHERE chat_id=? AND state='PENDING'",
                Integer.class,chat)).isOne();
        decide(student,chat,UUID.fromString(card.at("/action/id").asText()),true,200);
        assertThat(calls.get()).isEqualTo(2);
        assertThat(count()).isOne();
    }

    @Test void retryTransientErrorThenUseScopedReadOnlyFallback() throws Exception {
        firstResponse = "unavailable";
        tool("mySessions","{}");
        assertThat(ask(student,chat,"可预约场次").toString()).contains("A101").doesNotContain("直接查询");
        assertThat(calls.get()).isEqualTo(2);
        response = "busy";
        assertThat(ask(student,chat,"我的审核进度和导师意见").toString()).contains("直接查询","合成意见");
        assertThat(calls.get()).isEqualTo(4);
        assertThat(ask(student,chat,"全校开题进度").toString()).contains("未执行操作").doesNotContain("名启用学生");
        assertThat(ask(student,chat,"取消我的答辩预约").path("action").isNull()).isTrue();
        assertThat(count()).isZero();
    }

    @Test void noRetryForCredentialsOrLongRetryAfterAndNoWritesWhenTimedOut() throws Exception {
        response = "defer";
        assertThat(ask(admin,chat,"各场答辩还有多少名额？").toString()).contains("直接查询","A101");
        response = "denied";
        assertThat(ask(teacher,UUID.randomUUID(),"待审核报告").toString()).contains("直接查询","待审核");
        assertThat(calls.get()).isEqualTo(2);
        response = "slow";
        long start = System.nanoTime();
        var result = ask(student,UUID.randomUUID(),"帮我约第二场");
        assertThat(result.path("text").asText()).contains("超时","未执行操作");
        assertThat(result.path("action").isNull()).isTrue();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)).isLessThan(3000);
        assertThat(calls.get()).isEqualTo(4);
        assertThat(count()).isZero();
    }

    @Test void teacherCanLoseAccessBetweenTurns() throws Exception {
        var pending = student(false);
        tool("pendingReviews","{}");
        assertThat(ask(teacher,chat,"待审核").toString()).contains(pending.name());
        assertThat(prompt).doesNotContain("prepareBooking","overview");
        tool("submissions","{\"student\":\"#1\"}");
        assertThat(ask(teacher,chat,"第一个的提交").toString()).contains(pending.name(),"第 1 版");
        tool("revisionStatus","{\"student\":\"#1\"}");
        assertThat(ask(teacher,chat,"修改情况").toString()).contains("未启用");
        db.update("UPDATE student_profile SET advisor_id=NULL WHERE user_id=?",pending.id());
        assertThat(ask(teacher,chat,"再看看").toString()).contains("无权访问").doesNotContain(pending.name());
    }

    @Test void adminQueries() throws Exception {
        tool("overview","{}");
        assertThat(ask(admin,chat,"全校进度").toString()).contains("审核通过待预约");
        assertThat(prompt).doesNotContain("mySessions","pendingReviews");
        tool("capacity","{}");
        assertThat(ask(admin,chat,"容量").toString()).contains("9/9");
        tool("studentStatus",json.writeValueAsString(Map.of("student","学生代号A")));
        assertThat(ask(admin,chat,"查"+student.name()).toString()).contains(student.name(),"审核通过待预约");
        assertThat(prompt).doesNotContain(student.name()).contains("学生代号A");
    }

    @Test void duplicateMessageAndRedisLimit() throws Exception {
        tool("mySessions","{}");
        UUID request = UUID.randomUUID();
        var input = Map.of("chatId",chat,"requestId",request,"text","场次");
        postAs(student,"messages",input,200);
        postAs(student,"messages",input,409);
        postAs(student,"messages",Map.of("chatId",chat,"requestId",request,"text","预约"),409);
        cache.opsForValue().set("paperly:assistant:"+student.id(),"20");
        assertThat(ask(student,chat,"场次").toString()).contains("请求较多");
        assertThat(calls.get()).isOne();
    }

    @Test void bookingRateLimitStillApplies() throws Exception {
        var id = prepare(student,chat);
        cache.opsForValue().set("paperly:{defense-book}:student:"+student.id(),"1000");
        decide(student,chat,id,true,429);
        assertThat(count()).isZero();
    }

    @Test void twoStudentsCompeteForLastSeat() throws Exception {
        var other = student(true);
        var otherChat = UUID.randomUUID();
        var a = prepare(student,chat);
        var b = prepare(other,otherChat);
        for (int i=1;i<=8;i++) {
            var id = student(true).id();
            db.update("""
                    INSERT INTO defense_session_assignment(id,session_id,student_id,expected_round,seat_number,created_by,source)
                    VALUES (?,?,?,1,?,?,'STUDENT')
                    """,UUID.randomUUID(),second,id,i,id);
        }
        var pool = Executors.newFixedThreadPool(2);
        try {
            var go = new CountDownLatch(1);
            var x = pool.submit(() -> {go.await(); return confirmStatus(student,chat,a);});
            var y = pool.submit(() -> {go.await(); return confirmStatus(other,otherChat,b);});
            go.countDown();
            assertThat(List.of(x.get(),y.get())).containsExactlyInAnyOrder(200,409);
            assertThat(count()).isEqualTo(9);
        } finally { pool.shutdownNow(); }
    }

    int confirmStatus(UserPrincipal u, UUID c, UUID id) throws Exception {
        var auth = new UsernamePasswordAuthenticationToken(u,null,List.of(new SimpleGrantedAuthority("ROLE_STUDENT")));
        return mvc.perform(post("/api/v1/assistant/decisions").with(authentication(auth)).with(csrf())
                .contentType("application/json").content(json.writeValueAsBytes(Map.of("chatId",c,"actionId",id,"confirm",true))))
                .andReturn().getResponse().getStatus();
    }
}
