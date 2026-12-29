package cn.paperly.summary;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Repository
public class SummaryJobs {
    public record View(String status, List<SummaryPipeline.Item> items, List<SummaryPipeline.Excerpt> excerpts,
                       String errorCode, boolean evidenceComplete) {}
    record Payload(List<SummaryPipeline.Item> items, List<SummaryPipeline.Excerpt> excerpts, List<String> selectedCategories) {}
    record Usage(long millis, Integer promptTokens, Integer completionTokens, int calls, boolean tokensComplete,
                 Integer cachedPromptTokens, boolean cacheUsageComplete) {
        Usage(long millis, Integer promptTokens, Integer completionTokens, int calls, boolean tokensComplete) {
            this(millis, promptTokens, completionTokens, calls, tokensComplete, null, false);
        }
    }
    record Claim(UUID id, UUID wordFileId, UUID token, String model, String prompt,
                 List<SummaryPipeline.Excerpt> previousEvidence, List<String> selectedCategories) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final boolean enabled;
    private final String model;
    private final String promptVersion;

    SummaryJobs(JdbcTemplate jdbc, ObjectMapper json,
                @Value("${paperly.summary.enabled}") boolean enabled,
                @Value("${paperly.summary.model}") String model,
                @Value("${paperly.summary.write-max-tokens}") int writeMaxTokens,
                @Value("${paperly.summary.delivery:BULK}") SummaryPipeline.Delivery delivery) {
        this.jdbc = jdbc;
        this.json = json;
        this.enabled = enabled;
        this.model = model;
        this.promptVersion = SummaryPrompt.versionForDelivery(writeMaxTokens, delivery);
    }

    public View read(UUID reportVersion, UUID round, UUID teacher) {
        if (!enabled) return new View("DISABLED", List.of(), List.of(), null, false);
        View view = find(reportVersion);
        if (!view.items().isEmpty() || !view.excerpts().isEmpty()) recordUse(round, teacher, false);
        return view;
    }

    @Transactional
    public View request(UUID reportVersion, UUID round, UUID teacher) {
        if (!enabled) return new View("DISABLED", List.of(), List.of(), null, false);
        expire(reportVersion);
        jdbc.update("""
                INSERT INTO defense_report_summary(id, report_version_id, requested_round_id, prompt_version, model_version, status)
                VALUES (?, ?, ?, ?, ?, 'QUEUED')
                ON CONFLICT (report_version_id, prompt_version, model_version) DO UPDATE SET
                    status = 'QUEUED', requested_at = clock_timestamp(), dispatch_after = clock_timestamp(),
                    error_code = NULL, requested_round_id = EXCLUDED.requested_round_id
                WHERE defense_report_summary.status = 'FAILED'
                """, UUID.randomUUID(), reportVersion, round, promptVersion, model);
        recordUse(round, teacher, true);
        return read(reportVersion, round, teacher);
    }

    private View find(UUID reportVersion) {
        return jdbc.query("""
                SELECT CASE WHEN timeout.code IS NOT NULL THEN 'FAILED' ELSE status END AS status,
                    result, coalesce(timeout.code, error_code) AS error_code
                FROM defense_report_summary
                CROSS JOIN LATERAL (SELECT CASE
                    WHEN status = 'QUEUED' AND requested_at <= statement_timestamp() - interval '5 minutes'
                        THEN 'QUEUE_TIMEOUT'
                    WHEN status = 'RUNNING' AND lease_until <= statement_timestamp() THEN 'WORKER_TIMEOUT'
                END AS code) timeout
                WHERE report_version_id = ? AND prompt_version = ? AND model_version = ?
                """, (rs, row) -> {
                    var payload = parse(rs.getString("result"));
                    return new View(rs.getString("status"), payload.items(), payload.excerpts(), rs.getString("error_code"),
                            payload.selectedCategories().containsAll(SummaryPipeline.CATEGORIES));
                }, reportVersion, promptVersion, model)
                .stream().findFirst().orElse(new View("NOT_REQUESTED", List.of(), List.of(), null, false));
    }

    private Payload parse(String value) {
        if (value == null) return new Payload(List.of(), List.of(), List.of());
        try {
            var payload = json.readValue(value, Payload.class);
            // Before staged delivery, any stored evidence came from one completed selection.
            return new Payload(payload.items(), payload.excerpts(), payload.selectedCategories() == null
                    ? (payload.excerpts().isEmpty() ? List.of() : SummaryPipeline.CATEGORIES) : payload.selectedCategories());
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid stored report summary", error);
        }
    }

    private void recordUse(UUID round, UUID teacher, boolean requested) {
        String column = requested ? "first_requested_at" : "first_served_at";
        jdbc.update("""
                INSERT INTO defense_report_summary_use(round_id, teacher_id, %1$s) VALUES (?, ?, clock_timestamp())
                ON CONFLICT (round_id, teacher_id) DO UPDATE SET %1$s = EXCLUDED.%1$s
                WHERE defense_report_summary_use.%1$s IS NULL
                """.formatted(column), round, teacher);
    }

    List<UUID> reserveDispatch() {
        // The durable job is authoritative. A lost publish can be retried, and multiple
        // messages for one ID cannot claim the same job concurrently.
        return jdbc.queryForList("""
                WITH due AS (
                    SELECT id FROM defense_report_summary
                    WHERE status = 'QUEUED' AND dispatch_after <= statement_timestamp()
                    ORDER BY requested_at LIMIT 16 FOR UPDATE SKIP LOCKED
                )
                UPDATE defense_report_summary j SET dispatch_after = clock_timestamp() + interval '30 seconds'
                FROM due WHERE j.id = due.id RETURNING j.id
                """, UUID.class);
    }

    @Transactional
    public Claim claim(UUID id) {
        UUID token = UUID.randomUUID();
        return jdbc.query("""
                WITH claimed AS (
                    UPDATE defense_report_summary j
                    SET status = 'RUNNING', lease_token = ?, lease_until = clock_timestamp() + interval '300 seconds'
                    FROM report_version v, defense_round r
                    WHERE j.id = ? AND j.status = 'QUEUED' AND v.id = j.report_version_id
                      AND r.id = j.requested_round_id AND r.locked_report_version_id = v.id AND r.state <> 'CANCELLED'
                      AND j.requested_at > statement_timestamp() - interval '5 minutes'
                    RETURNING j.id, j.requested_at, j.prompt_version, j.model_version, v.word_file_id, j.result
                ), attempt AS (
                    INSERT INTO defense_report_summary_attempt(token, summary_id, requested_at)
                    SELECT ?, id, requested_at FROM claimed RETURNING summary_id
                )
                SELECT * FROM claimed JOIN attempt ON attempt.summary_id = claimed.id
                """, (rs, row) -> new Claim(id, rs.getObject("word_file_id", UUID.class), token,
                rs.getString("model_version"), rs.getString("prompt_version"),
                parse(rs.getString("result")).excerpts(), parse(rs.getString("result")).selectedCategories()), token, id, token)
                .stream().findFirst().orElse(null);
    }

    @Transactional
    public void expire() {
        expire(null);
    }

    private void expire(UUID reportVersion) {
        jdbc.update("""
                WITH expired AS (
                    SELECT id, lease_token FROM defense_report_summary
                    WHERE (?::uuid IS NULL OR report_version_id = ?)
                      AND ((status = 'RUNNING' AND lease_until <= statement_timestamp())
                        OR (status = 'QUEUED' AND requested_at <= statement_timestamp() - interval '5 minutes'))
                    ORDER BY requested_at LIMIT 64 FOR UPDATE SKIP LOCKED
                ), failed AS (
                    UPDATE defense_report_summary j SET status = 'FAILED', lease_token = NULL, lease_until = NULL,
                        error_code = CASE WHEN expired.lease_token IS NULL THEN 'QUEUE_TIMEOUT' ELSE 'WORKER_TIMEOUT' END
                    FROM expired WHERE j.id = expired.id RETURNING expired.lease_token, j.error_code
                )
                UPDATE defense_report_summary_attempt a SET finished_at = clock_timestamp(), error_code = failed.error_code
                FROM failed WHERE a.token = failed.lease_token
                """, reportVersion, reportVersion);
    }

    @Transactional
    public boolean saveEvidence(Claim claim, List<SummaryPipeline.Excerpt> excerpts, List<String> selectedCategories)
            throws JsonProcessingException {
        var payload = json.writeValueAsString(new Payload(List.of(), excerpts, selectedCategories));
        return jdbc.update("""
                WITH saved AS (
                    UPDATE defense_report_summary SET result = CAST(? AS jsonb)
                    WHERE id = ? AND status = 'RUNNING' AND lease_token = ? AND lease_until > clock_timestamp()
                      AND coalesce(result->'selectedCategories', '[]'::jsonb) <@ CAST(? AS jsonb)
                      AND coalesce(result->'excerpts', '[]'::jsonb) <@ CAST(? AS jsonb)
                    RETURNING lease_token
                )
                UPDATE defense_report_summary_attempt a SET
                    first_evidence_at = CASE WHEN ? THEN coalesce(first_evidence_at, clock_timestamp()) ELSE first_evidence_at END,
                    all_evidence_at = CASE WHEN ? THEN coalesce(all_evidence_at, clock_timestamp()) ELSE all_evidence_at END
                FROM saved WHERE a.token = saved.lease_token
                """, payload, claim.id(), claim.token(), json.writeValueAsString(selectedCategories),
                json.writeValueAsString(excerpts), !excerpts.isEmpty(), selectedCategories.containsAll(SummaryPipeline.CATEGORIES)) == 1;
    }

    public boolean extracted(Claim claim, long extractionMs) {
        return jdbc.update("""
                UPDATE defense_report_summary_attempt a SET extracted_at = clock_timestamp(), extraction_ms = ?
                FROM defense_report_summary j WHERE j.id = ? AND j.status = 'RUNNING'
                    AND j.lease_token = ? AND j.lease_until > clock_timestamp() AND a.token = j.lease_token
                """, extractionMs, claim.id(), claim.token()) == 1;
    }

    @Transactional
    public void complete(Claim claim, SummaryPipeline.Output output, String failure, Usage usage) {
        String result = null;
        String errorCode = failure;
        if (output != null) {
            try {
                result = json.writeValueAsString(new Payload(output.items(), output.excerpts(), SummaryPipeline.CATEGORIES));
                errorCode = output.errorCode();
            } catch (JsonProcessingException error) {
                errorCode = "SUMMARY_STORAGE_FORMAT";
            }
        }
        int updated = jdbc.update("""
                UPDATE defense_report_summary SET status = ?, result = coalesce(CAST(? AS jsonb), result), error_code = ?,
                    lease_token = NULL, lease_until = NULL
                WHERE id = ? AND status = 'RUNNING' AND lease_token = ? AND lease_until > clock_timestamp()
                """, result != null ? "SUCCEEDED" : "FAILED", result, errorCode, claim.id(), claim.token());
        if (updated == 0) errorCode = "WORKER_TIMEOUT";
        jdbc.update("""
                UPDATE defense_report_summary_attempt SET finished_at = coalesce(finished_at, clock_timestamp()),
                    error_code = coalesce(error_code, ?), model_ms = ?, prompt_tokens = ?, completion_tokens = ?,
                    model_calls = ?, token_usage_complete = ?,
                    summary_ready_at = CASE WHEN ? THEN coalesce(summary_ready_at, clock_timestamp()) ELSE summary_ready_at END,
                    cached_prompt_tokens = ?, cache_usage_complete = ?, proposed_claims = ?, checked_claims = ?,
                    accepted_claims = ?, rejected_by_rules = ?
                WHERE token = ? AND model_calls IS NULL
                """, errorCode, usage == null ? null : usage.millis(), usage == null ? null : usage.promptTokens(),
                usage == null ? null : usage.completionTokens(), usage == null ? 0 : usage.calls(),
                usage == null || usage.tokensComplete(), updated == 1 && output != null && !output.items().isEmpty(),
                usage == null ? null : usage.cachedPromptTokens(), usage == null || usage.cacheUsageComplete(),
                output == null ? null : output.metrics().proposed(), output == null ? null : output.metrics().checked(),
                output == null ? null : output.metrics().accepted(), output == null ? null : output.metrics().rejectedByRules(), claim.token());
    }
}
