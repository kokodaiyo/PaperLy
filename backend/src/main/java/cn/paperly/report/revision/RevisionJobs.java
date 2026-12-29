package cn.paperly.report.revision;

import cn.paperly.ai.AihubmixChat;
import cn.paperly.common.ApiException;
import cn.paperly.files.ReportFiles;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Service
public class RevisionJobs {
    public record View(String status,String stage,String errorCode,JsonNode diff,JsonNode requirements,JsonNode items) {}
    record Claim(UUID id,UUID target,UUID advisor,UUID token,String hash,String model,
                 List<RevisionAssessment.Requirement> requirements,List<RevisionAssessment.Item> items) {}
    static class Inactive extends RuntimeException {}
    private final JdbcTemplate jdbc;
    private final RevisionContext contexts;
    private final ObjectMapper json;
    private final boolean enabled;
    private final String model;

    RevisionJobs(JdbcTemplate jdbc,RevisionContext contexts,ObjectMapper json,
                 @Value("${paperly.revision.enabled}") boolean enabled,@Value("${paperly.revision.model}") String model) {
        this.jdbc=jdbc; this.contexts=contexts; this.json=json; this.enabled=enabled; this.model=model;
    }

    private String encode(Object data) {
        try { return json.writeValueAsString(data); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }
    private String fingerprint(RevisionContext.Input input) {
        return ReportFiles.hash(encode(input).getBytes(StandardCharsets.UTF_8));
    }
    private JsonNode tree(String s) {
        try { return s==null?null:json.readTree(s); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }
    private <T> List<T> list(String s, Class<T> type) {
        try { return s==null?null:json.readValue(s,json.getTypeFactory().constructCollectionType(List.class,type)); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }

    @Transactional
    public View access(UUID target,UUID advisor,boolean generate) {
        if (generate) contexts.lockTask(target, advisor);
        var input=contexts.resolve(target,advisor);
        if (!enabled) return empty("DISABLED");
        if (input==null) {
            if (generate) throw new ApiException(HttpStatus.CONFLICT,"CHECK_UNAVAILABLE","当前任务没有可检查的有效修改意见");
            return empty("UNAVAILABLE");
        }
        String hash=fingerprint(input);
        if (generate) {
            expire(target);
            jdbc.update("""
                    INSERT INTO report_revision_check(id,target_id,advisor_id,publication_id,base_versions,input_hash,model,pipeline,status)
                    VALUES (?,?,?,?,?::jsonb,?,?,?,'QUEUED')
                    ON CONFLICT(target_id,advisor_id,input_hash,model,pipeline) DO UPDATE
                    SET status='QUEUED',stage='QUEUED',error_code=NULL,attempts=0,requested_at=clock_timestamp(),
                        available_at=clock_timestamp(),deadline=clock_timestamp()+interval '5 minutes', dispatch_after=clock_timestamp()
                    WHERE report_revision_check.status IN ('FAILED','STALE')
                    """, UUID.randomUUID(), target, advisor, input.publication(),
                    encode(input.bases().stream().map(RevisionContext.Version::id).toList()), hash, model,
                    RevisionAssessment.VERSION);
        }
        return jdbc.query("""
                SELECT *, (status IN ('QUEUED','RUNNING') AND deadline<=clock_timestamp()) AS expired
                FROM report_revision_check WHERE target_id=? AND advisor_id=? AND input_hash=? AND model=? AND pipeline=?
                """,(rs,i)->new View(rs.getBoolean("expired")?"FAILED":rs.getString("status"),rs.getString("stage"),
                rs.getBoolean("expired")?"CHECK_TIMEOUT":rs.getString("error_code"),tree(rs.getString("diff")),
                tree(rs.getString("requirements")),tree(rs.getString("items"))),
                target,advisor,hash,model,RevisionAssessment.VERSION).stream().findFirst().orElse(empty("NOT_REQUESTED"));
    }
    private static View empty(String state) { return new View(state,null,null,null,null,null); }

    void expire(UUID target) {
        jdbc.update("""
                WITH due AS (
                    SELECT id,lease_token,deadline,attempts FROM report_revision_check
                    WHERE (?::uuid IS NULL OR target_id=?) AND status IN ('QUEUED','RUNNING')
                      AND (deadline<=clock_timestamp() OR lease_until<=clock_timestamp())
                    ORDER BY requested_at LIMIT 64 FOR UPDATE SKIP LOCKED
                ), expired AS (
                    UPDATE report_revision_check j SET status=CASE WHEN due.deadline<=clock_timestamp() OR due.attempts>=3
                        THEN 'FAILED' ELSE 'QUEUED' END,error_code='CHECK_TIMEOUT',lease_token=NULL,lease_until=NULL,
                        available_at=clock_timestamp(),dispatch_after=clock_timestamp()
                    FROM due WHERE j.id=due.id RETURNING due.lease_token
                )
                UPDATE report_revision_check_attempt a SET finished_at=clock_timestamp(),error_code='CHECK_TIMEOUT',
                    usage_complete=false FROM expired WHERE a.token=expired.lease_token
                """,target,target);
    }
    List<UUID> dispatch() {
        expire(null);
        return jdbc.queryForList("""
                WITH due AS (SELECT id FROM report_revision_check WHERE status='QUEUED' AND dispatch_after<=clock_timestamp()
                    AND available_at<=clock_timestamp() AND pipeline=? AND deadline>clock_timestamp()
                    ORDER BY requested_at LIMIT 12 FOR UPDATE SKIP LOCKED)
                UPDATE report_revision_check j SET dispatch_after=clock_timestamp()+interval '15 seconds'
                FROM due WHERE j.id=due.id RETURNING j.id
                """,UUID.class,RevisionAssessment.VERSION);
    }
    @Transactional
    public Claim claim(UUID id) {
        UUID token=UUID.randomUUID();
        return jdbc.query("""
                WITH claimed AS (
                    UPDATE report_revision_check SET status='RUNNING',attempts=attempts+1,lease_token=?,
                        lease_until=clock_timestamp()+interval '90 seconds'
                    WHERE id=? AND status='QUEUED' AND deadline>clock_timestamp() AND pipeline=?
                      AND available_at<=clock_timestamp()
                    RETURNING *
                ), logged AS (
                    INSERT INTO report_revision_check_attempt(token,check_id,requested_at)
                    SELECT lease_token,id,requested_at FROM claimed RETURNING token
                ) SELECT claimed.* FROM claimed JOIN logged ON token=lease_token
                """,(rs,i)->new Claim(id,rs.getObject("target_id",UUID.class),rs.getObject("advisor_id",UUID.class),token,
                rs.getString("input_hash"),rs.getString("model"),list(rs.getString("requirements"),RevisionAssessment.Requirement.class),
                list(rs.getString("items"),RevisionAssessment.Item.class)),token,id,RevisionAssessment.VERSION)
                .stream().findFirst().orElse(null);
    }

    @Transactional
    public RevisionContext.Input active(Claim claim) {
        RevisionContext.Input input;
        try {
            contexts.lockTask(claim.target(), claim.advisor());
            input=contexts.resolve(claim.target(),claim.advisor());
        }
        catch (ApiException denied) { throw new Inactive(); }
        if (input==null || !claim.hash().equals(fingerprint(input))) throw new Inactive();
        if (jdbc.update("""
                UPDATE report_revision_check SET lease_until=clock_timestamp()+interval '90 seconds'
                WHERE id=? AND status='RUNNING' AND lease_token=? AND lease_until>clock_timestamp() AND deadline>clock_timestamp()
                """,claim.id(),claim.token())==0) throw new Inactive();
        return input;
    }

    @Transactional
    public void checkpoint(Claim c,String stage,Object diff,Object requirements,Object items,boolean done) {
        active(c);
        int n=jdbc.update("""
                UPDATE report_revision_check SET stage=?,diff=coalesce(?::jsonb,diff),
                    requirements=coalesce(?::jsonb,requirements), items=coalesce(?::jsonb,items),error_code=NULL,
                    status=CASE WHEN ? THEN 'SUCCEEDED' ELSE 'RUNNING' END,
                    lease_token=CASE WHEN ? THEN NULL ELSE lease_token END,lease_until=CASE WHEN ? THEN NULL ELSE lease_until END
                WHERE id=? AND lease_token=? AND lease_until>clock_timestamp() AND deadline>clock_timestamp()
                """,stage,diff==null?null:encode(diff),requirements==null?null:encode(requirements),
                items==null?null:encode(items),done,done,done,c.id(),c.token());
        if (n==0) throw new Inactive();
        jdbc.update("""
                UPDATE report_revision_check_attempt SET diff_at=CASE WHEN ? THEN coalesce(diff_at,clock_timestamp()) ELSE diff_at END,
                    first_item_at=CASE WHEN ? THEN coalesce(first_item_at,clock_timestamp()) ELSE first_item_at END,
                    finished_at=CASE WHEN ? THEN clock_timestamp() ELSE finished_at END WHERE token=?
                """,diff!=null,items instanceof List<?> l && !l.isEmpty(),done,c.token());
    }
    void usage(Claim c,AihubmixChat.Response response,long ms) {
        Integer in=response==null?null:response.promptTokens(), out=response==null?null:response.completionTokens();
        jdbc.update("""
                UPDATE report_revision_check_attempt SET model_calls=model_calls+1,model_ms=model_ms+?,
                    input_tokens=input_tokens+?,output_tokens=output_tokens+?,usage_complete=usage_complete AND ? WHERE token=?
                """,ms,in==null?0:in,out==null?0:out,in!=null && out!=null,c.token());
    }

    void comparisonTiming(Claim claim, long extractionMs, long diffMs) {
        jdbc.update("UPDATE report_revision_check_attempt SET extraction_ms=?,diff_ms=? WHERE token=?",
                extractionMs, diffMs, claim.token());
    }

    void retrievalTiming(Claim claim,long millis) {
        jdbc.update("UPDATE report_revision_check_attempt SET retrieval_ms=retrieval_ms+? WHERE token=?",
                millis, claim.token());
    }
    @Transactional
    public void fail(Claim c,String code,boolean retry) {
        int n=jdbc.update("""
                UPDATE report_revision_check SET status=CASE WHEN ? THEN 'STALE' WHEN ? AND attempts<3
                    AND deadline>clock_timestamp()+interval '12 seconds' THEN 'QUEUED' ELSE 'FAILED' END,
                    error_code=?,available_at=clock_timestamp()+attempts*interval '4 seconds',dispatch_after=clock_timestamp()+attempts*interval '4 seconds',lease_token=NULL,lease_until=NULL
                WHERE id=? AND lease_token=? AND status='RUNNING' AND lease_until>clock_timestamp()
                ""","CONTEXT_CHANGED".equals(code),retry,code,c.id(),c.token());
        if (n==1) jdbc.update("UPDATE report_revision_check_attempt SET finished_at=clock_timestamp(),error_code=? WHERE token=?",code,c.token());
    }

    List<String> privateValues(RevisionContext.Input input) {
        var versions=new ArrayList<>(input.bases()); versions.add(input.target());
        var names=new ArrayList<String>();
        for (var v:versions) names.addAll(jdbc.queryForList("""
                SELECT value FROM report_version v, jsonb_each_text(v.snapshot #> '{data,basicInfo}')
                WHERE v.id=? AND key IN ('name','studentNumber','supervisor','className','college','major')
                """,String.class,v.id()));
        if (input.publication()!=null) names.addAll(jdbc.queryForList("""
                SELECT teacher_name FROM defense_publication_score WHERE publication_id=?
                """,String.class,input.publication()));
        return names;
    }
}
