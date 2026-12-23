\set ON_ERROR_STOP on
\if :{?mixed}
\else
\set mixed false
\endif
BEGIN;

CREATE TEMP TABLE load_students ON COMMIT DROP AS
SELECT n,
       md5('paperly-load-student-' || n)::uuid AS student_id,
       md5('paperly-load-report-' || n)::uuid AS report_id,
       md5('paperly-load-draft-' || n)::uuid AS draft_id,
       md5('paperly-load-job-' || n)::uuid AS job_id,
       md5('paperly-load-version-' || n)::uuid AS version_id,
       CASE WHEN n <= 2000 THEN (n - 1) / 8 + 1 ELSE 251 END AS session_number
FROM generate_series(1, 2201) AS n;

INSERT INTO app_user(id, login_name, name, role, password_hash)
SELECT t.student_id, 'LOAD-' || t.n, '压力测试学生 ' || t.n, 'STUDENT', demo.password_hash
FROM load_students t CROSS JOIN app_user demo WHERE demo.login_name = '2026000001' AND demo.password_hash IS NOT NULL;

\if :mixed
INSERT INTO app_user(id, login_name, name, role, password_hash)
SELECT md5('paperly-load-student-' || n)::uuid, 'LOAD-' || n, '压力测试学生 ' || n, 'STUDENT', demo.password_hash
FROM generate_series(2202, 4201) AS n CROSS JOIN app_user demo
WHERE demo.login_name = '2026000001' AND demo.password_hash IS NOT NULL;

INSERT INTO student_profile(user_id, college, major, class_name)
SELECT id, '测试学院', '测试专业', '测试班级' FROM app_user
WHERE login_name LIKE 'LOAD-%' AND id NOT IN (SELECT student_id FROM load_students);
\endif

INSERT INTO student_profile(user_id, college, major, class_name, advisor_id)
SELECT student_id, '测试学院', '测试专业', '测试班级', '00000000-0000-0000-0000-000000000002' FROM load_students;

INSERT INTO student_report(id, student_id) SELECT report_id, student_id FROM load_students;
INSERT INTO report_draft(id, report_id) SELECT draft_id, report_id FROM load_students;

-- 预约只读取报告审核状态。压测不会生成、下载或修改文档。
INSERT INTO report_file(id, kind, file_name, object_key, bytes, sha256) VALUES
('10000000-0000-0000-0000-000000000001', 'DOCX', '合成测试.docx', 'load-only-docx', 1, repeat('0', 64)),
('10000000-0000-0000-0000-000000000002', 'PDF', '合成测试.pdf', 'load-only-pdf', 1, repeat('0', 64));

INSERT INTO document_job(id, draft_id, owner_id, revision, input_json, input_hash, status, word_file_id, pdf_file_id)
SELECT job_id, draft_id, student_id, 1, '{}', repeat('0', 64), 'SUCCEEDED',
       '10000000-0000-0000-0000-000000000001', '10000000-0000-0000-0000-000000000002'
FROM load_students;

INSERT INTO report_version(id, report_id, number, job_id, snapshot, word_file_id, pdf_file_id, lifecycle)
SELECT version_id, report_id, 1, job_id, '{}',
       '10000000-0000-0000-0000-000000000001', '10000000-0000-0000-0000-000000000002', 'REVIEWED'
FROM load_students;

INSERT INTO report_review(version_id, review_type, decision, reviewer_id, comment, reviewed_at)
SELECT version_id, 'PRE_DEFENSE', 'APPROVED', '00000000-0000-0000-0000-000000000002', '合成报告通过', clock_timestamp()
FROM load_students;

UPDATE student_report r
SET latest_nonwithdrawn_version_id = t.version_id, current_defense_version_id = t.version_id
FROM load_students t WHERE t.report_id = r.id;

INSERT INTO defense_group(id, name, leader_id)
SELECT md5('paperly-load-group-' || n)::uuid, '压力测试组 ' || n, '00000000-0000-0000-0000-000000000002'
FROM generate_series(1, 251) AS n;

INSERT INTO defense_group_member(group_id, teacher_id)
SELECT id, leader_id FROM defense_group;

INSERT INTO defense_session(id, group_id, starts_at, ends_at, location, booking_opens_at, booking_closes_at)
SELECT md5('paperly-load-session-' || n)::uuid, md5('paperly-load-group-' || n)::uuid,
       slot.starts_at, slot.starts_at + interval '3 hours', '测试教室 ' || n,
       clock_timestamp() - interval '1 hour', clock_timestamp() + interval '1 hour'
FROM generate_series(1, 251) AS n
CROSS JOIN (
    SELECT ((CURRENT_TIMESTAMP AT TIME ZONE 'Asia/Shanghai')::date + 10 + time '09:00') AT TIME ZONE 'Asia/Shanghai' AS starts_at
) AS slot;

INSERT INTO defense_session_teacher(session_id, teacher_id, leader)
SELECT s.id, g.leader_id, true FROM defense_session s JOIN defense_group g ON g.id = s.group_id;

COMMIT;

SELECT n, md5('paperly-load-session-' || (CASE WHEN n <= 2000 THEN (n - 1) / 8 + 1 ELSE 251 END))::uuid
FROM generate_series(1, 2201) AS n ORDER BY n;

\if :mixed
SELECT n, null FROM generate_series(2202, 4201) AS n ORDER BY n;
\endif
