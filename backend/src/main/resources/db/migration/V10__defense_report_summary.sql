CREATE TABLE defense_report_summary (
    id UUID PRIMARY KEY,
    report_version_id UUID NOT NULL REFERENCES report_version(id),
    prompt_version TEXT NOT NULL,
    model_version TEXT NOT NULL,
    requested_round_id UUID NOT NULL REFERENCES defense_round(id),
    status TEXT NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    requested_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    dispatch_after TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    lease_token UUID,
    lease_until TIMESTAMPTZ,
    result JSONB,
    error_code TEXT,
    UNIQUE (report_version_id, prompt_version, model_version)
);
CREATE INDEX idx_summary_dispatch ON defense_report_summary(dispatch_after) WHERE status = 'QUEUED';
CREATE INDEX idx_summary_lease ON defense_report_summary(lease_until) WHERE status = 'RUNNING';

CREATE TABLE defense_report_summary_attempt (
    token UUID PRIMARY KEY,
    summary_id UUID NOT NULL REFERENCES defense_report_summary(id),
    requested_at TIMESTAMPTZ NOT NULL,
    started_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    finished_at TIMESTAMPTZ,
    error_code TEXT,
    model_ms BIGINT,
    prompt_tokens INTEGER,
    completion_tokens INTEGER
);

CREATE TABLE defense_report_summary_use (
    round_id UUID NOT NULL,
    teacher_id UUID NOT NULL,
    first_requested_at TIMESTAMPTZ,
    first_served_at TIMESTAMPTZ,
    PRIMARY KEY (round_id, teacher_id),
    FOREIGN KEY (round_id, teacher_id) REFERENCES defense_round_teacher(round_id, teacher_id) ON DELETE CASCADE
);
