package cn.paperly.jobs;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
class DocumentOutbox {
    record Dispatch(UUID jobId, UUID token, int attempts) {}

    private final JdbcTemplate jdbc;

    DocumentOutbox(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // The caller is in the transaction that creates the job or schedules its next attempt.
    void enqueue(UUID jobId) {
        jdbc.update("""
                INSERT INTO document_dispatch(job_id, next_publish_at)
                SELECT id, available_at FROM document_job WHERE id = ?
                ON CONFLICT (job_id) DO UPDATE SET next_publish_at = EXCLUDED.next_publish_at,
                    publish_token = NULL, publish_attempts = 0
                """, jobId);
    }

    List<Dispatch> reserve() {
        UUID token = UUID.randomUUID();
        return jdbc.query("""
                WITH due AS (
                    SELECT job_id FROM document_dispatch WHERE next_publish_at <= statement_timestamp()
                    ORDER BY next_publish_at, job_id LIMIT 32 FOR UPDATE SKIP LOCKED
                )
                UPDATE document_dispatch d SET publish_token = ?, publish_attempts = d.publish_attempts + 1,
                    next_publish_at = clock_timestamp() + interval '30 seconds'
                FROM due WHERE d.job_id = due.job_id RETURNING d.job_id, d.publish_attempts
                """, (rs, row) -> new Dispatch(rs.getObject(1, UUID.class), token, rs.getInt(2)), token);
    }

    void published(Dispatch dispatch) {
        jdbc.update("DELETE FROM document_dispatch WHERE job_id = ? AND publish_token = ?",
                dispatch.jobId(), dispatch.token());
    }

    void retry(Dispatch dispatch) {
        int delaySeconds = Math.min(60, 1 << Math.min(6, dispatch.attempts()));
        jdbc.update("""
                UPDATE document_dispatch SET publish_token = NULL,
                    next_publish_at = clock_timestamp() + (? * interval '1 second')
                WHERE job_id = ? AND publish_token = ?
                """, delaySeconds, dispatch.jobId(), dispatch.token());
    }
}
