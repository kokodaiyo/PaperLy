CREATE TABLE report_review (
    version_id UUID PRIMARY KEY REFERENCES report_version(id) ON DELETE CASCADE,
    review_type VARCHAR(24) NOT NULL CHECK (review_type IN ('PRE_DEFENSE', 'POST_DEFENSE')),
    decision VARCHAR(20) NOT NULL CHECK (decision IN ('APPROVED', 'CHANGES_REQUESTED')),
    reviewer_id UUID REFERENCES app_user(id),
    comment VARCHAR(1000),
    reviewed_at TIMESTAMPTZ NOT NULL,
    -- A reviewer can be unknown only for a record migrated from V4.
    CHECK (reviewer_id IS NULL OR (comment IS NOT NULL AND btrim(comment) <> ''))
);

INSERT INTO report_review(version_id, review_type, decision, comment, reviewed_at)
SELECT id, 'PRE_DEFENSE', status, review_comment, coalesce(reviewed_at, submitted_at)
FROM report_version WHERE status IN ('APPROVED', 'CHANGES_REQUESTED');

DROP INDEX idx_one_live_job_submission;
DROP INDEX idx_one_pending_report;
ALTER TABLE report_version DROP CONSTRAINT report_version_status_check;
ALTER TABLE report_version RENAME COLUMN status TO lifecycle;
UPDATE report_version SET lifecycle = CASE
    WHEN lifecycle = 'PENDING_REVIEW' THEN 'OPEN'
    ELSE 'REVIEWED' END
WHERE lifecycle <> 'WITHDRAWN';
ALTER TABLE report_version
    ALTER COLUMN lifecycle SET DEFAULT 'OPEN',
    ADD CHECK (lifecycle IN ('OPEN', 'REVIEWED', 'WITHDRAWN')),
    ADD COLUMN source_version_id UUID REFERENCES report_version(id),
    DROP COLUMN review_comment,
    DROP COLUMN reviewed_at;

UPDATE report_version v SET source_version_id = previous.id
FROM report_version previous WHERE previous.report_id = v.report_id AND previous.number = v.number - 1;

CREATE UNIQUE INDEX idx_one_live_job_submission ON report_version(job_id) WHERE lifecycle <> 'WITHDRAWN';
CREATE UNIQUE INDEX idx_one_pending_report ON report_version(report_id) WHERE lifecycle = 'OPEN';

ALTER TABLE student_report
    ADD COLUMN latest_nonwithdrawn_version_id UUID REFERENCES report_version(id) ON DELETE SET NULL,
    ADD COLUMN current_defense_version_id UUID REFERENCES report_version(id) ON DELETE SET NULL;
UPDATE student_report r SET
    latest_nonwithdrawn_version_id = (
        SELECT id FROM report_version v WHERE v.report_id = r.id AND v.lifecycle <> 'WITHDRAWN'
        ORDER BY number DESC LIMIT 1),
    current_defense_version_id = (
        SELECT v.id FROM report_version v JOIN report_review w ON w.version_id = v.id
        WHERE v.report_id = r.id AND w.review_type = 'PRE_DEFENSE' AND w.decision = 'APPROVED'
        ORDER BY v.number DESC LIMIT 1);

CREATE VIEW report_version_history AS
SELECT v.*, coalesce(w.review_type, 'PRE_DEFENSE') AS review_type,
       CASE v.lifecycle WHEN 'OPEN' THEN 'PENDING_REVIEW' WHEN 'WITHDRAWN' THEN 'WITHDRAWN'
            ELSE w.decision END AS status,
       w.comment AS review_comment, w.reviewed_at, w.reviewer_id, u.name AS reviewer_name
FROM report_version v
LEFT JOIN report_review w ON w.version_id = v.id
LEFT JOIN app_user u ON u.id = w.reviewer_id;

CREATE TABLE notification_outbox (
    event_key TEXT PRIMARY KEY,
    recipient_id UUID NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    kind VARCHAR(40) NOT NULL,
    title VARCHAR(120) NOT NULL,
    summary VARCHAR(300) NOT NULL,
    target_id UUID NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    last_error VARCHAR(200),
    delivered_at TIMESTAMPTZ,
    failed_at TIMESTAMPTZ
);
CREATE INDEX idx_notification_outbox_ready ON notification_outbox(next_attempt_at)
    WHERE delivered_at IS NULL AND failed_at IS NULL;
CREATE TABLE user_notification (
    id UUID PRIMARY KEY,
    event_key TEXT NOT NULL UNIQUE,
    recipient_id UUID NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    kind VARCHAR(40) NOT NULL,
    title VARCHAR(120) NOT NULL,
    summary VARCHAR(300) NOT NULL,
    target_id UUID NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    read_at TIMESTAMPTZ
);
CREATE INDEX idx_user_notifications ON user_notification(recipient_id, occurred_at DESC, id DESC);
CREATE INDEX idx_user_notifications_unread ON user_notification(recipient_id) WHERE read_at IS NULL;

-- Pending reports already in the system must be actionable after upgrading.
INSERT INTO notification_outbox(event_key, recipient_id, kind, title, summary, target_id, occurred_at)
SELECT 'REPORT_SUBMITTED:' || v.id || ':' || p.advisor_id, p.advisor_id, 'REPORT_SUBMITTED',
       '开题报告待审核', u.name || '提交了第 ' || v.number || ' 版开题报告。', v.id, v.submitted_at
FROM report_version v JOIN student_report r ON r.id = v.report_id
JOIN student_profile p ON p.user_id = r.student_id JOIN app_user u ON u.id = p.user_id
WHERE v.lifecycle = 'OPEN' AND p.advisor_id IS NOT NULL;
