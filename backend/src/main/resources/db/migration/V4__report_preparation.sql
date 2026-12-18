CREATE TABLE report_file (
    id UUID PRIMARY KEY,
    owner_id UUID REFERENCES app_user(id),
    kind VARCHAR(16) NOT NULL CHECK (kind IN ('SECTION','EXCEL','TEMPLATE','DOCX','PDF')),
    file_name VARCHAR(255) NOT NULL,
    object_key VARCHAR(255) NOT NULL UNIQUE,
    bytes BIGINT NOT NULL CHECK (bytes > 0),
    sha256 CHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE report_template (
    singleton BOOLEAN PRIMARY KEY DEFAULT true CHECK (singleton),
    file_id UUID NOT NULL REFERENCES report_file(id),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE report_draft_course (
    draft_id UUID NOT NULL REFERENCES report_draft(id) ON DELETE CASCADE,
    position INTEGER NOT NULL CHECK (position >= 0),
    name VARCHAR(300) NOT NULL CHECK (btrim(name) <> ''),
    credits NUMERIC(8,2) NOT NULL CHECK (credits > 0 AND mod(credits, 0.5) = 0),
    grade VARCHAR(40) NOT NULL,
    PRIMARY KEY(draft_id, position)
);
CREATE TABLE report_draft_section (
    draft_id UUID NOT NULL REFERENCES report_draft(id) ON DELETE CASCADE,
    section VARCHAR(16) NOT NULL CHECK (section IN ('rationale','objectives','design','features','conditions')),
    file_id UUID NOT NULL REFERENCES report_file(id),
    PRIMARY KEY(draft_id, section)
);
CREATE TABLE course_import_preview (
    id UUID PRIMARY KEY,
    draft_id UUID NOT NULL REFERENCES report_draft(id) ON DELETE CASCADE,
    owner_id UUID NOT NULL REFERENCES app_user(id),
    file_id UUID NOT NULL REFERENCES report_file(id),
    rows_json JSONB NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    confirmed_revision BIGINT
);
CREATE TABLE document_job (
    id UUID PRIMARY KEY,
    draft_id UUID NOT NULL REFERENCES report_draft(id) ON DELETE CASCADE,
    owner_id UUID NOT NULL REFERENCES app_user(id),
    revision BIGINT NOT NULL,
    input_json JSONB NOT NULL,
    input_hash CHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED','RUNNING','RETRY_WAIT','SUCCEEDED','FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0,
    available_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    lease_until TIMESTAMPTZ,
    lease_token UUID,
    word_file_id UUID REFERENCES report_file(id),
    pdf_file_id UUID REFERENCES report_file(id),
    pages INTEGER,
    error_code VARCHAR(80),
    error_message TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMPTZ,
    CHECK (status <> 'SUCCEEDED' OR (word_file_id IS NOT NULL AND pdf_file_id IS NOT NULL))
);
CREATE UNIQUE INDEX idx_one_active_generation ON document_job(draft_id) WHERE status IN ('QUEUED','RUNNING','RETRY_WAIT');
CREATE INDEX idx_document_job_dispatch ON document_job(status, available_at);
CREATE TABLE report_version (
    id UUID PRIMARY KEY,
    report_id UUID NOT NULL REFERENCES student_report(id) ON DELETE CASCADE,
    number INTEGER NOT NULL CHECK (number > 0),
    job_id UUID NOT NULL REFERENCES document_job(id),
    snapshot JSONB NOT NULL,
    word_file_id UUID NOT NULL REFERENCES report_file(id),
    pdf_file_id UUID NOT NULL REFERENCES report_file(id),
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING_REVIEW' CHECK (status IN ('PENDING_REVIEW','APPROVED','CHANGES_REQUESTED','WITHDRAWN')),
    review_comment VARCHAR(1000),
    reviewed_at TIMESTAMPTZ,
    submitted_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    withdrawn_at TIMESTAMPTZ,
    UNIQUE(report_id, number)
);
CREATE UNIQUE INDEX idx_one_live_job_submission ON report_version(job_id) WHERE status <> 'WITHDRAWN';
CREATE UNIQUE INDEX idx_one_pending_report ON report_version(report_id) WHERE status = 'PENDING_REVIEW';
CREATE TABLE report_event (
    id UUID PRIMARY KEY,
    actor_id UUID NOT NULL REFERENCES app_user(id),
    report_id UUID NOT NULL REFERENCES student_report(id) ON DELETE CASCADE,
    version_id UUID REFERENCES report_version(id),
    action VARCHAR(40) NOT NULL,
    trace_id VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
