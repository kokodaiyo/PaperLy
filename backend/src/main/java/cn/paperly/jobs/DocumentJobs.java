package cn.paperly.jobs;

import cn.paperly.common.ApiException;
import cn.paperly.documents.*;
import cn.paperly.files.ReportFiles;
import cn.paperly.identity.*;
import cn.paperly.report.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.time.Instant;
import java.util.*;

@Service
public class DocumentJobs {
    public record Snapshot(ReportData data, UUID templateId, Map<String,UUID> sectionFileIds,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String generatorVersion) {}
    public record Job(UUID id, long revision, String status, int attempts, Instant createdAt, Instant completedAt,
                      Instant nextAttemptAt, String errorCode, String errorMessage, UUID wordFileId, UUID pdfFileId, Integer pages, boolean stale) {}
    private final JdbcTemplate jdbc;
    private final ReportService drafts;
    private final CurrentUser current;
    private final AccountService accounts;
    private final TemplateService templates;
    private final ObjectMapper mapper;
    private final DocumentOutbox outbox;
    public DocumentJobs(JdbcTemplate jdbc, ReportService drafts, CurrentUser current, AccountService accounts,
                        TemplateService templates, ObjectMapper mapper, DocumentOutbox outbox) {
        this.jdbc = jdbc; this.drafts = drafts; this.current = current; this.accounts = accounts; this.templates = templates; this.mapper = mapper;
        this.outbox = outbox;
    }
    public Snapshot snapshot(ReportDtos.Draft draft) {
        var me = accounts.me(); var sections = new TreeMap<String,String>(); var ids = new TreeMap<String,UUID>();
        draft.sections().forEach((k,v) -> { sections.put(k, k + ".docx"); ids.put(k,v.id()); });
        var basic = new ReportData.BasicInfo(me.name(), me.studentNumber(), me.college(), me.major(), me.className(), draft.topic(), me.supervisor());
        var plans = draft.plans().stream().map(p -> new ReportData.Plan(p.startDate(),p.endDate(),p.work(),p.outcome())).toList();
        return new Snapshot(new ReportData(draft.id() + ":" + draft.revision(),basic,draft.reportDate(),draft.courses(),plans,sections),templates.id(),ids,ReportGenerator.FORMAT_VERSION);
    }
    public String encode(Snapshot snapshot) { try { return mapper.writer().with(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsString(snapshot); } catch(Exception e) { throw new IllegalStateException(e); } }
    public String hash(Snapshot snapshot) { return ReportFiles.hash(encode(snapshot).getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
    public Snapshot decode(String json) { try { return mapper.readValue(json,Snapshot.class); } catch(Exception e) { throw new IllegalStateException(e); } }
    @Transactional public Job create(long expectedRevision) {
        var actor = current.requireRole("STUDENT"); UUID id = drafts.lock(expectedRevision);
        var snapshot = snapshot(drafts.get());
        try { snapshot.data().validate(); } catch(DocumentException e) { throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,e.code(),e.getMessage()); }
        String hash = hash(snapshot);
        var active = jdbc.query("SELECT id, input_hash FROM document_job WHERE draft_id = ? AND status IN ('QUEUED','RUNNING','RETRY_WAIT')",
                (rs,n) -> new Object[]{rs.getObject(1,UUID.class),rs.getString(2)}, id);
        if (!active.isEmpty()) {
            if (hash.equals(active.get(0)[1])) return get((UUID)active.get(0)[0]);
            throw new ApiException(HttpStatus.CONFLICT,"DOCUMENT_JOB_IN_PROGRESS","上一份报告仍在生成，请等待任务结束后再生成当前内容");
        }
        var complete = jdbc.query("SELECT id FROM document_job WHERE draft_id=? AND input_hash=? AND status='SUCCEEDED' ORDER BY created_at DESC LIMIT 1", (rs,n) -> rs.getObject(1,UUID.class),id,hash);
        if (!complete.isEmpty()) return get(complete.get(0));
        UUID job = UUID.randomUUID();
        jdbc.update("INSERT INTO document_job(id,draft_id,owner_id,revision,input_json,input_hash) VALUES (?,?,?,?,?::jsonb,?)",job,id,actor.id(),expectedRevision,encode(snapshot),hash);
        outbox.enqueue(job);
        return get(job);
    }
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ) public Job get(UUID id) {
        UUID actor = current.get().id();
        var rows = jdbc.query("SELECT * FROM document_job WHERE id=? AND owner_id=?", (rs,n) -> row(rs), id,actor);
        if (rows.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND,"DOCUMENT_JOB_NOT_FOUND","文档任务不存在或无权访问");
        return rows.get(0);
    }
    public Job latest(UUID draftId) {
        var rows = jdbc.query("SELECT * FROM document_job WHERE draft_id=? AND owner_id=? ORDER BY created_at DESC LIMIT 1",(rs,n) -> row(rs),draftId,current.get().id());
        return rows.isEmpty()?null:rows.get(0);
    }
    private Job row(java.sql.ResultSet rs) throws java.sql.SQLException {
        String currentHash = hash(snapshot(drafts.get()));
        return new Job(rs.getObject("id",UUID.class),rs.getLong("revision"),rs.getString("status"),rs.getInt("attempts"),
                instant(rs,"created_at"),instant(rs,"completed_at"),instant(rs,"available_at"),rs.getString("error_code"),rs.getString("error_message"),
                rs.getObject("word_file_id",UUID.class),rs.getObject("pdf_file_id",UUID.class),(Integer)rs.getObject("pages"),!currentHash.equals(rs.getString("input_hash")));
    }
    private Instant instant(java.sql.ResultSet rs,String field) throws java.sql.SQLException { var value=rs.getTimestamp(field);return value==null?null:value.toInstant(); }
}
