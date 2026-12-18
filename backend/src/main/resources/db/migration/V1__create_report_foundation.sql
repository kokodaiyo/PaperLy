CREATE TABLE app_user (
    id UUID PRIMARY KEY,
    login_name VARCHAR(32) NOT NULL UNIQUE,
    name VARCHAR(100) NOT NULL CHECK (btrim(name) <> ''),
    role VARCHAR(16) NOT NULL CHECK (role IN ('STUDENT', 'TEACHER', 'ADMIN')),
    enabled BOOLEAN NOT NULL DEFAULT true,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE student_profile (
    user_id UUID PRIMARY KEY REFERENCES app_user(id),
    college VARCHAR(100) NOT NULL,
    major VARCHAR(100) NOT NULL,
    class_name VARCHAR(100) NOT NULL,
    advisor_id UUID NOT NULL REFERENCES app_user(id)
);

CREATE TABLE student_report (
    id UUID PRIMARY KEY,
    student_id UUID NOT NULL UNIQUE REFERENCES student_profile(user_id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE report_draft (
    id UUID PRIMARY KEY,
    report_id UUID NOT NULL UNIQUE REFERENCES student_report(id),
    topic VARCHAR(300) NOT NULL DEFAULT '',
    report_date DATE,
    revision BIGINT NOT NULL DEFAULT 0 CHECK (revision >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE report_draft_plan (
    id UUID PRIMARY KEY,
    draft_id UUID NOT NULL REFERENCES report_draft(id) ON DELETE CASCADE,
    position INTEGER NOT NULL CHECK (position >= 0),
    start_date DATE NOT NULL,
    end_date DATE NOT NULL,
    work VARCHAR(2000) NOT NULL CHECK (btrim(work) <> ''),
    outcome VARCHAR(2000) NOT NULL CHECK (btrim(outcome) <> ''),
    UNIQUE (draft_id, position),
    CHECK (start_date <= end_date)
);

CREATE INDEX idx_student_profile_advisor ON student_profile(advisor_id);
