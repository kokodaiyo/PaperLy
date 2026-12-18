CREATE TABLE defense_group (
    id UUID PRIMARY KEY,
    name VARCHAR(100) NOT NULL CHECK (btrim(name) <> ''),
    leader_id UUID NOT NULL REFERENCES app_user(id)
);
CREATE UNIQUE INDEX idx_defense_group_name ON defense_group (lower(name));

CREATE TABLE defense_group_member (
    group_id UUID NOT NULL REFERENCES defense_group(id),
    teacher_id UUID NOT NULL REFERENCES app_user(id),
    PRIMARY KEY (group_id, teacher_id)
);
ALTER TABLE defense_group ADD CONSTRAINT defense_group_leader_is_member
    FOREIGN KEY (id, leader_id) REFERENCES defense_group_member(group_id, teacher_id)
    DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE defense_session (
    id UUID PRIMARY KEY,
    group_id UUID NOT NULL REFERENCES defense_group(id),
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL,
    location VARCHAR(200) NOT NULL CHECK (btrim(location) <> ''),
    booking_opens_at TIMESTAMPTZ NOT NULL,
    booking_closes_at TIMESTAMPTZ NOT NULL,
    state VARCHAR(12) NOT NULL DEFAULT 'SCHEDULED'
        CHECK (state IN ('SCHEDULED', 'STARTED', 'ENDED', 'MOVED')),
    moved_to_session_id UUID REFERENCES defense_session(id),
    CHECK (starts_at < ends_at AND booking_opens_at <= booking_closes_at AND booking_closes_at <= starts_at),
    CHECK ((state = 'MOVED') = (moved_to_session_id IS NOT NULL))
);
CREATE UNIQUE INDEX idx_defense_group_slot ON defense_session (group_id, starts_at) WHERE state <> 'MOVED';
CREATE INDEX idx_defense_session_schedule ON defense_session (state, starts_at);

CREATE TABLE defense_session_teacher (
    session_id UUID NOT NULL REFERENCES defense_session(id),
    teacher_id UUID NOT NULL REFERENCES app_user(id),
    leader BOOLEAN NOT NULL,
    PRIMARY KEY (session_id, teacher_id)
);
CREATE UNIQUE INDEX idx_defense_session_leader ON defense_session_teacher (session_id) WHERE leader;
CREATE INDEX idx_defense_teacher_sessions ON defense_session_teacher (teacher_id, session_id);

CREATE TABLE defense_session_assignment (
    id UUID PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES defense_session(id),
    student_id UUID NOT NULL REFERENCES student_profile(user_id),
    expected_round INTEGER NOT NULL CHECK (expected_round > 0),
    seat_number SMALLINT NOT NULL CHECK (seat_number BETWEEN 1 AND 9),
    state VARCHAR(10) NOT NULL DEFAULT 'ACTIVE' CHECK (state IN ('ACTIVE', 'CANCELLED', 'USED')),
    source VARCHAR(10) NOT NULL CHECK (source IN ('STUDENT', 'ADMIN')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    created_by UUID NOT NULL REFERENCES app_user(id),
    reason VARCHAR(1000),
    replaces_id UUID UNIQUE REFERENCES defense_session_assignment(id),
    cancelled_at TIMESTAMPTZ,
    cancelled_by UUID REFERENCES app_user(id),
    cancellation_reason VARCHAR(1000),
    CHECK ((state = 'CANCELLED') = (cancelled_at IS NOT NULL AND cancelled_by IS NOT NULL)),
    CHECK (source = 'STUDENT' OR (reason IS NOT NULL AND btrim(reason) <> ''))
);
CREATE UNIQUE INDEX idx_defense_active_student_round
    ON defense_session_assignment (student_id, expected_round) WHERE state IN ('ACTIVE', 'USED');
CREATE UNIQUE INDEX idx_defense_occupied_seat
    ON defense_session_assignment (session_id, seat_number) WHERE state IN ('ACTIVE', 'USED');
CREATE INDEX idx_defense_session_assignments ON defense_session_assignment (session_id, created_at);

CREATE TABLE defense_round (
    id UUID PRIMARY KEY,
    assignment_id UUID NOT NULL UNIQUE REFERENCES defense_session_assignment(id),
    student_id UUID NOT NULL REFERENCES student_profile(user_id),
    session_id UUID NOT NULL REFERENCES defense_session(id),
    number INTEGER NOT NULL CHECK (number > 0),
    locked_report_version_id UUID NOT NULL REFERENCES report_version(id),
    state VARCHAR(24) NOT NULL CHECK (state IN ('IN_PROGRESS', 'AWAITING_RESULT')),
    UNIQUE (student_id, number)
);

CREATE TABLE defense_round_teacher (
    round_id UUID NOT NULL REFERENCES defense_round(id),
    teacher_id UUID NOT NULL REFERENCES app_user(id),
    leader BOOLEAN NOT NULL,
    PRIMARY KEY (round_id, teacher_id)
);

CREATE TABLE defense_schedule_event (
    id UUID PRIMARY KEY,
    actor_id UUID NOT NULL REFERENCES app_user(id),
    entity_id UUID NOT NULL,
    action VARCHAR(40) NOT NULL,
    reason VARCHAR(1000),
    before_value JSONB,
    after_value JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

CREATE VIEW defense_student_progress AS
SELECT p.user_id, u.login_name AS student_number, u.name, p.college, p.major, p.class_name, u.enabled,
       advisor.name AS advisor_name, s.starts_at, s.location, g.name AS group_name,
       CASE WHEN r.state IS NOT NULL THEN r.state
            WHEN a.id IS NOT NULL THEN 'BOOKED'
            WHEN v.lifecycle = 'OPEN' THEN 'PENDING_REVIEW'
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
LEFT JOIN defense_round r ON r.assignment_id = a.id
LEFT JOIN defense_session s ON s.id = a.session_id
LEFT JOIN defense_group g ON g.id = s.group_id;
