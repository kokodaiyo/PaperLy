ALTER TABLE document_job ADD COLUMN started_at TIMESTAMPTZ;

CREATE TABLE document_dispatch (
    job_id UUID PRIMARY KEY REFERENCES document_job(id) ON DELETE CASCADE,
    next_publish_at TIMESTAMPTZ NOT NULL,
    publish_token UUID,
    publish_attempts INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX idx_document_dispatch_due ON document_dispatch(next_publish_at, job_id);
CREATE INDEX idx_document_job_lease ON document_job(lease_until) WHERE status = 'RUNNING';

-- Jobs accepted before this migration use the same dispatch path as new jobs.
INSERT INTO document_dispatch(job_id, next_publish_at)
SELECT id, available_at FROM document_job WHERE status IN ('QUEUED', 'RETRY_WAIT');

-- A committed report_file and a pending output for the same key are mutually exclusive.
-- Keep pending objects independently of the draft so a job deletion cannot leak them.
CREATE TABLE document_output_upload (
    object_key UUID PRIMARY KEY,
    job_id UUID NOT NULL,
    lease_token UUID NOT NULL,
    discarding BOOLEAN NOT NULL DEFAULT false,
    cleanup_after TIMESTAMPTZ NOT NULL DEFAULT (clock_timestamp() + interval '1 hour')
);
CREATE INDEX idx_document_output_upload_due ON document_output_upload(cleanup_after);
