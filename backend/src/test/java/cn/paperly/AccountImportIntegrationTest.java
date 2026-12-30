package cn.paperly;

import cn.paperly.identity.AccountExcel;
import cn.paperly.identity.UserPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "paperly.account-import.max-rows=5")
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Testcontainers
@org.springframework.test.annotation.DirtiesContext
class AccountImportIntegrationTest {
    private static final String BASE = "/api/v1/admin/users/import";
    @Container @ServiceConnection static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired PasswordEncoder passwords;

    @BeforeEach void clear() {
        jdbc.update("DELETE FROM account_import_preview");
        jdbc.update("DELETE FROM account_event");
        jdbc.update("DELETE FROM spring_session");
        jdbc.update("DELETE FROM student_profile WHERE user_id <> '00000000-0000-0000-0000-000000000001'");
        jdbc.update("DELETE FROM app_user WHERE login_name NOT IN ('admin','2026000001','T-DEMO')");
    }

    @Test void previewDoesNotCreateAccountsAndConfirmCreatesMixedRolesWithTextIds() throws Exception {
        JsonNode preview = preview(excel(new Object[]{"学生","0000123","学生甲","计算机学院","软件工程","一班"},
                new Object[]{"老师","T001","老师甲","","",""}, new Object[]{"","","","","",""}));
        assertThat(preview.get("canConfirm").asBoolean()).isTrue();
        assertThat(preview.get("totalRows").asInt()).isEqualTo(2);
        assertThat(preview.get("rows").get(0).get("loginName").asText()).isEqualTo("0000123");
        assertThat(count("0000123","T001")).isZero();
        String id = preview.get("previewId").asText();
        confirm(id).andExpect(status().isOk()).andExpect(jsonPath("$.importedCount").value(2));
        assertThat(count("0000123","T001")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM student_profile p JOIN app_user u ON p.user_id=u.id WHERE u.login_name='0000123'", Integer.class)).isEqualTo(1);
        for (String name : List.of("0000123","T001")) {
            String hash = jdbc.queryForObject("SELECT password_hash FROM app_user WHERE login_name=?", String.class, name);
            assertThat(passwords.matches("123456",hash)).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_event WHERE action='USER_CREATED'", Integer.class)).isEqualTo(2);
    }

    @Test void allRowErrorsAreVisibleAndWholeInvalidBatchIsBlocked() throws Exception {
        JsonNode p = preview(excel(new Object[]{"学生","DUP","学生一","学院","专业","班级"},
                new Object[]{"老师","DUP","老师一","","",""},
                new Object[]{"学生","admin","学生二","","专业","班级"},
                new Object[]{"管理员","NEWADMIN","管理员","","",""}));
        assertThat(p.get("canConfirm").asBoolean()).isFalse();
        assertThat(p.get("previewId").isNull()).isTrue();
        assertThat(p.get("errorRows").asInt()).isEqualTo(4);
        assertThat(p.get("rows").get(0).get("rowNumber").asInt()).isEqualTo(2);
        assertThat(p.toString()).contains("文件中重复","系统中已存在","请填写学院","只能创建学生或老师");
        assertThat(count("DUP","NEWADMIN")).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_import_preview", Integer.class)).isZero();
    }

    @Test void confirmationRechecksConflictsAndNeverOverwritesExistingAccount() throws Exception {
        String id = preview(excel(teacher("RACE1"),teacher("RACE2"))).get("previewId").asText();
        String hash = passwords.encode("my-password");
        jdbc.update("INSERT INTO app_user(id,login_name,name,role,password_hash) VALUES (?, 'RACE2','原老师','TEACHER',?)",UUID.randomUUID(),hash);
        confirm(id).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMPORT_CONFLICT"));
        assertThat(count("RACE1")).isZero();
        assertThat(jdbc.queryForObject("SELECT password_hash FROM app_user WHERE login_name='RACE2'",String.class)).isEqualTo(hash);
        assertThat(jdbc.queryForObject("SELECT confirmed_at FROM account_import_preview WHERE id=?::uuid",String.class,id)).isNull();
    }

    @Test void repeatedAndConcurrentConfirmationsOnlyCreateOneBatch() throws Exception {
        String id = preview(excel(teacher("ONCE1"),teacher("ONCE2"))).get("previewId").asText();
        var gate = new CountDownLatch(1);
        var first = CompletableFuture.supplyAsync(() -> concurrentConfirm(id,gate));
        var second = CompletableFuture.supplyAsync(() -> concurrentConfirm(id,gate));
        gate.countDown();
        JsonNode a=first.get(), b=second.get();
        assertThat(a).isEqualTo(b);
        assertThat(count("ONCE1","ONCE2")).isEqualTo(2);
        jdbc.update("UPDATE account_import_preview SET created_at=CURRENT_TIMESTAMP-INTERVAL '2 hours', expires_at=CURRENT_TIMESTAMP-INTERVAL '1 hour' WHERE id=?::uuid",id);
        JsonNode retry=mapper.readTree(confirm(id).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(retry).isEqualTo(a);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_event WHERE action='USER_CREATED'",Integer.class)).isEqualTo(2);
    }

    @Test void databaseFailureHalfwayRollsBackAccountsProfilesEventsAndReceipt() throws Exception {
        String id = preview(excel(new Object[]{"学生","ROLLBACK1","学生","学院","专业","班级"},teacher("ROLLBACK2"))).get("previewId").asText();
        jdbc.execute("CREATE FUNCTION qa_fail_import() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.login_name='ROLLBACK2' THEN RAISE EXCEPTION 'qa forced insert failure'; END IF; RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER qa_fail_import BEFORE INSERT ON app_user FOR EACH ROW EXECUTE FUNCTION qa_fail_import()");
        try {
            confirm(id).andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
            assertThat(count("ROLLBACK1","ROLLBACK2")).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_event WHERE action='USER_CREATED'",Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT confirmed_at FROM account_import_preview WHERE id=?::uuid",String.class,id)).isNull();
        } finally {
            jdbc.execute("DROP TRIGGER qa_fail_import ON app_user"); jdbc.execute("DROP FUNCTION qa_fail_import()");
        }
        confirm(id).andExpect(status().isOk()).andExpect(jsonPath("$.importedCount").value(2));
    }

    @Test void overlappingBatchesAreAtomicWhenConfirmedConcurrently() throws Exception {
        String one = preview(excel(teacher("BATCH_A"), teacher("BATCH_SHARED"))).get("previewId").asText();
        String two = preview(excel(teacher("BATCH_SHARED"), teacher("BATCH_B"))).get("previewId").asText();
        var gate = new CountDownLatch(1);
        java.util.function.Function<String, Integer> run = id -> {
            try { gate.await(); return confirm(id).andReturn().getResponse().getStatus(); }
            catch (Exception e) { throw new RuntimeException(e); }
        };
        var a = CompletableFuture.supplyAsync(() -> run.apply(one));
        var b = CompletableFuture.supplyAsync(() -> run.apply(two));
        gate.countDown();
        assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder(200, 409);
        assertThat(count("BATCH_A", "BATCH_SHARED", "BATCH_B")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_event WHERE action='USER_CREATED'", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_import_preview WHERE confirmed_at IS NOT NULL", Integer.class)).isEqualTo(1);
    }

    @Test void macrosAndOversizedUncompressedEntriesAreRejectedBeforeParsing() throws Exception {
        for (String entry : List.of("xl/vbaProject.bin", "xl/worksheets/sheet1.xml")) {
            var bytes = new ByteArrayOutputStream();
            try (var zip = new java.util.zip.ZipOutputStream(bytes)) {
                zip.putNextEntry(new java.util.zip.ZipEntry(entry));
                if (entry.endsWith(".bin")) zip.write(new byte[]{1});
                else for (int i = 0; i <= 4096; i++) zip.write(new byte[8192]);
                zip.closeEntry();
            }
            as("admin", upload(bytes.toByteArray())).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_EXCEL"));
        }
    }

    @Test void onlyPreviewOwnerCanConfirmAndExpiredPreviewCreatesNothing() throws Exception {
        String id = preview(excel(teacher("OWNER1"))).get("previewId").asText();
        jdbc.update("INSERT INTO app_user(id,login_name,name,role,password_hash) VALUES (?, 'other-admin','另一管理员','ADMIN',?)",UUID.randomUUID(),passwords.encode("123"));
        as("other-admin",post(BASE+"/confirm").contentType(MediaType.APPLICATION_JSON).content("{\"previewId\":\""+id+"\"}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("IMPORT_PREVIEW_NOT_FOUND"));
        jdbc.update("UPDATE account_import_preview SET created_at=CURRENT_TIMESTAMP-INTERVAL '2 hours', expires_at=CURRENT_TIMESTAMP-INTERVAL '1 hour' WHERE id=?::uuid",id);
        confirm(id).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMPORT_PREVIEW_EXPIRED"));
        assertThat(count("OWNER1")).isZero();
    }

    @Test void templateIsValidWorkbookWithTextColumnAndNoExampleAccounts() throws Exception {
        var result=as("admin",get(BASE+"/template")).andExpect(status().isOk()).andReturn();
        try(var workbook=new XSSFWorkbook(new java.io.ByteArrayInputStream(result.getResponse().getContentAsByteArray()))) {
            assertThat(workbook.getSheetAt(0).getRow(0).getCell(1).getStringCellValue()).isEqualTo("学工号");
            assertThat(workbook.getSheetAt(0).getColumnStyle(1).getDataFormatString()).isEqualTo("@");
            assertThat(workbook.getSheetAt(0).getLastRowNum()).isZero();
            assertThat(workbook.getNumberOfSheets()).isEqualTo(2);
        }
    }

    @Test void formulaAndLongNumericIdsAreRejectedWhileSafeIntegersAreAccepted() throws Exception {
        byte[] bytes=excel(teacher("FORMULA"),teacher("LONG"),teacher("NUMBER"));
        try(var workbook=new XSSFWorkbook(new java.io.ByteArrayInputStream(bytes));var output=new ByteArrayOutputStream()) {
            workbook.getSheetAt(0).getRow(1).getCell(1).setCellFormula("1+1");
            workbook.getSheetAt(0).getRow(2).getCell(1).setCellValue(1234567890123456d);
            workbook.getSheetAt(0).getRow(3).getCell(1).setCellValue(12345678d);
            workbook.write(output);
            JsonNode p=preview(output.toByteArray());
            assertThat(p.get("errorRows").asInt()).isEqualTo(2);
            assertThat(p.get("rows").get(2).get("loginName").asText()).isEqualTo("12345678");
            assertThat(p.get("rows").get(2).get("errors").isEmpty()).isTrue();
        }
    }

    @Test void invalidHeadersExtraPasswordColumnsEmptyCorruptAndWrongTypeAreRejected() throws Exception {
        as("admin",multipart(BASE+"/preview").file(new MockMultipartFile("file","bad.xls","application/octet-stream",new byte[]{1})))
                .andExpect(status().isUnsupportedMediaType());
        as("admin",multipart(BASE+"/preview").file(new MockMultipartFile("file","bad.xlsx","application/octet-stream",new byte[]{1,2,3})))
                .andExpect(status().isBadRequest());
        as("admin",multipart(BASE+"/preview").file(new MockMultipartFile("file","empty.xlsx","application/octet-stream",new byte[0])))
                .andExpect(status().isBadRequest());
        byte[] bytes=excel(teacher("BADHEADER"));
        try(var workbook=new XSSFWorkbook(new java.io.ByteArrayInputStream(bytes));var output=new ByteArrayOutputStream()) {
            workbook.getSheetAt(0).getRow(0).createCell(6).setCellValue("密码");workbook.write(output);
            as("admin",upload(output.toByteArray())).andExpect(status().isBadRequest());
        }
        as("admin",upload(excel())).andExpect(status().isBadRequest());
        as("admin",multipart(BASE+"/preview")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_UPLOAD"));
    }

    @Test void uploadAndRowLimitsAndRolesAreEnforced() throws Exception {
        as("admin",upload(excel(teacher("A1"),teacher("A2"),teacher("A3"),teacher("A4"),teacher("A5"),teacher("A6"))))
                .andExpect(status().isPayloadTooLarge()).andExpect(jsonPath("$.code").value("TOO_MANY_ROWS"));
        as("admin",upload(new byte[10*1024*1024+1])).andExpect(status().isPayloadTooLarge());
        for(String name:List.of("2026000001","T-DEMO")) {
            as(name,upload(excel(teacher("UNAUTHORIZED")))).andExpect(status().isForbidden());
            as(name,get(BASE+"/template")).andExpect(status().isForbidden());
            as(name,post(BASE+"/confirm").contentType(MediaType.APPLICATION_JSON).content("{\"previewId\":\""+UUID.randomUUID()+"\"}"))
                    .andExpect(status().isForbidden());
        }
    }

    private JsonNode preview(byte[] bytes) throws Exception {
        return mapper.readTree(as("admin",upload(bytes)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }
    private MockHttpServletRequestBuilder upload(byte[] bytes) {return multipart(BASE+"/preview").file(new MockMultipartFile("file","账号.xlsx","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",bytes));}
    private ResultActions confirm(String id) throws Exception {return as("admin",post(BASE+"/confirm").contentType(MediaType.APPLICATION_JSON).content("{\"previewId\":\""+id+"\"}"));}
    private JsonNode concurrentConfirm(String id,CountDownLatch gate) {try {gate.await();return mapper.readTree(confirm(id).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());}catch(Exception e){throw new RuntimeException(e);}}
    private ResultActions as(String name,MockHttpServletRequestBuilder request) throws Exception {
        UserPrincipal user=jdbc.queryForObject("SELECT id,login_name,name,role,auth_version FROM app_user WHERE login_name=?",(rs,n)->new UserPrincipal(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getString(4),rs.getLong(5)),name);
        var auth=UsernamePasswordAuthenticationToken.authenticated(user,null,List.of(new SimpleGrantedAuthority("ROLE_"+user.role())));
        return mvc.perform(request.with(authentication(auth)).with(csrf()));
    }
    private int count(String... names) {return jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE login_name IN ("+String.join(",",Collections.nCopies(names.length,"?"))+")",Integer.class,(Object[])names);}
    private Object[] teacher(String login) {return new Object[]{"老师",login,"老师姓名","","",""};}
    private byte[] excel(Object[]... rows) throws Exception {
        try(var workbook=new XSSFWorkbook();var output=new ByteArrayOutputStream()) {
            var sheet=workbook.createSheet("账号");var header=sheet.createRow(0);
            for(int col=0;col<AccountExcel.HEADERS.size();col++) header.createCell(col).setCellValue(AccountExcel.HEADERS.get(col));
            for(int index=0;index<rows.length;index++){var row=sheet.createRow(index+1);for(int col=0;col<rows[index].length;col++)row.createCell(col).setCellValue(String.valueOf(rows[index][col]));}
            workbook.write(output);return output.toByteArray();
        }
    }
}
