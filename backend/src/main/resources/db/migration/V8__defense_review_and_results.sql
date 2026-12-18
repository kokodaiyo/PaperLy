ALTER TABLE defense_round DROP CONSTRAINT defense_round_state_check,
    DROP CONSTRAINT defense_round_student_id_number_key,
    ADD CHECK (state IN ('IN_PROGRESS', 'AWAITING_RESULT', 'PUBLISHED', 'CORRECTING', 'CANCELLED')),
    ADD COLUMN ready_notice_id UUID,
    ADD COLUMN locked_group_name VARCHAR(100),
    ADD COLUMN cancellation_reason VARCHAR(1000),
    ADD COLUMN cancelled_at TIMESTAMPTZ,
    ADD CHECK ((state = 'CANCELLED') = (cancelled_at IS NOT NULL AND cancellation_reason IS NOT NULL));
UPDATE defense_round r SET locked_group_name = g.name
FROM defense_session s JOIN defense_group g ON g.id = s.group_id WHERE s.id = r.session_id;
ALTER TABLE defense_round ALTER COLUMN locked_group_name SET NOT NULL;
CREATE UNIQUE INDEX idx_defense_live_round_number ON defense_round(student_id, number) WHERE state <> 'CANCELLED';
CREATE UNIQUE INDEX idx_defense_one_correction ON defense_round(student_id) WHERE state = 'CORRECTING';
CREATE UNIQUE INDEX idx_defense_round_leader ON defense_round_teacher(round_id) WHERE leader;

CREATE TABLE defense_score (
    id UUID PRIMARY KEY,
    round_id UUID NOT NULL,
    teacher_id UUID NOT NULL,
    state VARCHAR(12) NOT NULL CHECK (state IN ('DRAFT', 'SUBMITTED', 'RETURNED', 'LOCKED')),
    score SMALLINT CHECK (score BETWEEN 0 AND 100),
    comment VARCHAR(1000),
    return_reason VARCHAR(1000),
    submitted_at TIMESTAMPTZ,
    UNIQUE (round_id, teacher_id),
    FOREIGN KEY (round_id, teacher_id) REFERENCES defense_round_teacher(round_id, teacher_id),
    CHECK (state NOT IN ('SUBMITTED', 'LOCKED') OR
           (score IS NOT NULL AND coalesce(btrim(comment), '') <> '' AND submitted_at IS NOT NULL))
);

CREATE TABLE defense_result_publication (
    id UUID PRIMARY KEY,
    round_id UUID NOT NULL REFERENCES defense_round(id),
    revision INTEGER NOT NULL CHECK (revision >= 1),
    outcome VARCHAR(24) NOT NULL CHECK (outcome IN ('PASS', 'PASS_WITH_REVISION', 'FAIL')),
    final_score SMALLINT NOT NULL CHECK (final_score BETWEEN 0 AND 100),
    group_opinion VARCHAR(1000) NOT NULL CHECK (btrim(group_opinion) <> ''),
    group_name VARCHAR(100) NOT NULL,
    published_by UUID NOT NULL REFERENCES app_user(id),
    published_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (round_id, revision),
    UNIQUE (round_id, id),
    CHECK (outcome = 'FAIL' OR final_score >= 60)
);

ALTER TABLE defense_round ADD COLUMN current_publication_id UUID,
    ADD FOREIGN KEY (id, current_publication_id) REFERENCES defense_result_publication(round_id, id),
    ADD CHECK ((state = 'PUBLISHED') = (current_publication_id IS NOT NULL));

CREATE TABLE defense_publication_score (
    publication_id UUID NOT NULL,
    round_id UUID NOT NULL,
    teacher_id UUID NOT NULL,
    teacher_name VARCHAR(100) NOT NULL,
    score SMALLINT NOT NULL CHECK (score BETWEEN 0 AND 100),
    comment VARCHAR(1000) NOT NULL CHECK (btrim(comment) <> ''),
    leader BOOLEAN NOT NULL,
    PRIMARY KEY (publication_id, teacher_id),
    FOREIGN KEY (round_id, publication_id) REFERENCES defense_result_publication(round_id, id),
    FOREIGN KEY (round_id, teacher_id) REFERENCES defense_round_teacher(round_id, teacher_id)
);

ALTER TABLE report_version ADD COLUMN source_defense_round_id UUID REFERENCES defense_round(id),
    ADD COLUMN source_publication_id UUID,
    ADD COLUMN task_type VARCHAR(24) NOT NULL DEFAULT 'PRE_DEFENSE' CHECK (task_type IN ('PRE_DEFENSE', 'POST_DEFENSE')),
    ADD FOREIGN KEY (source_defense_round_id, source_publication_id) REFERENCES defense_result_publication(round_id, id),
    ADD CHECK ((source_defense_round_id IS NULL) = (source_publication_id IS NULL));
UPDATE report_version v SET task_type = w.review_type FROM report_review w WHERE w.version_id = v.id;
CREATE INDEX idx_report_version_source_publication ON report_version(source_publication_id, number DESC);

DROP VIEW report_version_history;
CREATE VIEW report_version_history AS
SELECT v.*, v.task_type AS review_type,
       CASE v.lifecycle WHEN 'OPEN' THEN 'PENDING_REVIEW' WHEN 'WITHDRAWN' THEN 'WITHDRAWN'
            ELSE w.decision END AS status,
       w.comment AS review_comment, w.reviewed_at, w.reviewer_id, u.name AS reviewer_name
FROM report_version v
LEFT JOIN report_review w ON w.version_id = v.id
LEFT JOIN app_user u ON u.id = w.reviewer_id;

CREATE OR REPLACE VIEW defense_student_progress AS
SELECT p.user_id, u.login_name AS student_number, u.name, p.college, p.major, p.class_name, u.enabled,
       advisor.name AS advisor_name, s.starts_at, s.location, g.name AS group_name,
       CASE WHEN EXISTS (SELECT 1 FROM defense_round correction
                             WHERE correction.student_id = p.user_id AND correction.state = 'CORRECTING') THEN 'CORRECTING'
            WHEN a.state = 'ACTIVE' THEN 'BOOKED'
            WHEN r.state IN ('IN_PROGRESS', 'AWAITING_RESULT') THEN r.state
            WHEN pub.outcome = 'PASS' THEN 'COMPLETED'
            WHEN pub.outcome = 'PASS_WITH_REVISION' AND v.source_publication_id = pub.id AND w.decision = 'APPROVED' THEN 'COMPLETED'
            WHEN pub.outcome = 'PASS_WITH_REVISION' AND v.source_publication_id = pub.id AND v.lifecycle = 'OPEN' THEN 'AWAITING_REVISION_REVIEW'
            WHEN pub.outcome = 'FAIL' AND v.source_publication_id = pub.id AND w.decision = 'APPROVED' THEN 'AWAITING_FOLLOWUP_ASSIGNMENT'
            WHEN pub.outcome = 'FAIL' AND v.source_publication_id = pub.id AND v.lifecycle = 'OPEN' THEN 'AWAITING_FOLLOWUP_REVIEW'
            WHEN pub.id IS NOT NULL THEN 'REVISION_REQUIRED'
            WHEN v.lifecycle = 'OPEN' THEN 'PENDING_REVIEW'
            WHEN w.review_type = 'PRE_DEFENSE' AND w.decision = 'APPROVED' AND EXISTS (
                SELECT 1 FROM defense_round cancelled WHERE cancelled.student_id = p.user_id
                  AND cancelled.number = 1 AND cancelled.state = 'CANCELLED') THEN 'AWAITING_REASSIGNMENT'
            WHEN w.review_type = 'PRE_DEFENSE' AND w.decision = 'APPROVED' THEN 'ELIGIBLE'
            WHEN w.decision = 'CHANGES_REQUESTED' THEN 'CHANGES_REQUESTED'
            ELSE 'NOT_SUBMITTED' END AS status
FROM student_profile p JOIN app_user u ON u.id = p.user_id
LEFT JOIN app_user advisor ON advisor.id = p.advisor_id
LEFT JOIN student_report report ON report.student_id = p.user_id
LEFT JOIN report_version v ON v.id = report.latest_nonwithdrawn_version_id
LEFT JOIN report_review w ON w.version_id = v.id
LEFT JOIN LATERAL (
    SELECT a.* FROM defense_session_assignment a
    WHERE a.student_id = p.user_id AND a.state IN ('ACTIVE', 'USED')
    ORDER BY a.expected_round DESC LIMIT 1
) a ON true
LEFT JOIN LATERAL (
    SELECT r.* FROM defense_round r WHERE r.student_id = p.user_id AND r.state <> 'CANCELLED'
    ORDER BY r.number DESC LIMIT 1
) r ON true
LEFT JOIN defense_result_publication pub ON pub.id = r.current_publication_id
LEFT JOIN defense_session s ON s.id = a.session_id
LEFT JOIN defense_group g ON g.id = s.group_id;
