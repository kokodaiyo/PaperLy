ALTER TABLE report_version
    ADD COLUMN submitted_advisor_id UUID REFERENCES app_user(id),
    ADD COLUMN course_file_id UUID REFERENCES report_file(id);

-- The last confirmed import at the generation revision supplies the original worksheet.
UPDATE report_version v SET course_file_id = (
    SELECT p.file_id FROM course_import_preview p
    WHERE p.draft_id = j.draft_id AND p.confirmed_revision <= j.revision
    ORDER BY p.confirmed_revision DESC LIMIT 1
)
FROM document_job j WHERE j.id = v.job_id;

-- Keep the existing view columns and append the new references.
CREATE OR REPLACE VIEW report_version_history AS
SELECT v.id, v.report_id, v.number, v.job_id, v.snapshot, v.word_file_id, v.pdf_file_id,
       v.lifecycle, v.submitted_at, v.withdrawn_at, v.source_version_id,
       coalesce(w.review_type, 'PRE_DEFENSE') AS review_type,
       CASE v.lifecycle WHEN 'OPEN' THEN 'PENDING_REVIEW' WHEN 'WITHDRAWN' THEN 'WITHDRAWN'
            ELSE w.decision END AS status,
       w.comment AS review_comment, w.reviewed_at, w.reviewer_id, u.name AS reviewer_name,
       v.submitted_advisor_id, v.course_file_id
FROM report_version v
LEFT JOIN report_review w ON w.version_id = v.id
LEFT JOIN app_user u ON u.id = w.reviewer_id;
