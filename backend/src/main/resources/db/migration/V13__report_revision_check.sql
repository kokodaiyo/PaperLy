CREATE TABLE report_revision_check (
    id uuid PRIMARY KEY,
    target_id uuid NOT NULL REFERENCES report_version(id) ON DELETE CASCADE,
    advisor_id uuid NOT NULL REFERENCES app_user(id),
    publication_id uuid REFERENCES defense_result_publication(id),
    base_versions jsonb NOT NULL CHECK (jsonb_typeof(base_versions) = 'array'),
    input_hash text NOT NULL,
    model text NOT NULL,
    pipeline text NOT NULL,
    status text NOT NULL CHECK(status IN ('QUEUED','RUNNING','SUCCEEDED','FAILED','STALE')),
    stage text NOT NULL DEFAULT 'QUEUED',
    requested_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    dispatch_after timestamptz NOT NULL DEFAULT clock_timestamp(),
    available_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    deadline timestamptz NOT NULL DEFAULT clock_timestamp() + interval '5 minutes',
    attempts integer NOT NULL DEFAULT 0,
    lease_token uuid,
    lease_until timestamptz,
    error_code text,
    diff jsonb,
    requirements jsonb,
    items jsonb NOT NULL DEFAULT '[]',
    UNIQUE(target_id,advisor_id,input_hash,model,pipeline)
);
CREATE INDEX idx_revision_dispatch ON report_revision_check(dispatch_after) WHERE status='QUEUED';
CREATE INDEX idx_revision_lease ON report_revision_check(lease_until) WHERE status='RUNNING';

CREATE TABLE report_revision_check_attempt (
    token uuid PRIMARY KEY,
    check_id uuid NOT NULL REFERENCES report_revision_check ON DELETE CASCADE,
    requested_at timestamptz NOT NULL,
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at timestamptz,
    diff_at timestamptz,
    first_item_at timestamptz,
    extraction_ms bigint NOT NULL DEFAULT 0,
    diff_ms bigint NOT NULL DEFAULT 0,
    retrieval_ms bigint NOT NULL DEFAULT 0,
    model_calls integer NOT NULL DEFAULT 0,
    model_ms bigint NOT NULL DEFAULT 0,
    input_tokens bigint NOT NULL DEFAULT 0,
    output_tokens bigint NOT NULL DEFAULT 0,
    usage_complete boolean NOT NULL DEFAULT true,
    error_code text
);
