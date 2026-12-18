\set ON_ERROR_STOP on
WITH expected AS (
    SELECT id, login_name FROM app_user WHERE login_name LIKE 'DOCLOAD-' || :'group' || '-%'
), observed AS (
    SELECT j.*, e.login_name, w.owner_id AS word_owner, p.owner_id AS pdf_owner,
        w.kind AS word_kind, p.kind AS pdf_kind
    FROM expected e JOIN document_job j ON j.owner_id = e.id
    LEFT JOIN report_file w ON w.id = j.word_file_id
    LEFT JOIN report_file p ON p.id = j.pdf_file_id
)
SELECT json_build_object(
    'users', (SELECT count(*) FROM expected),
    'jobs', count(*),
    'succeeded', count(*) FILTER (WHERE status = 'SUCCEEDED'),
    'correct', count(*) FILTER (WHERE owner_id = word_owner AND owner_id = pdf_owner
        AND word_kind = 'DOCX' AND pdf_kind = 'PDF' AND pages > 0
        AND input_json #>> '{data,basicInfo,studentNumber}' = login_name),
    'uniqueWords', count(DISTINCT word_file_id), 'uniquePdfs', count(DISTINCT pdf_file_id),
    'maxAttempts', max(attempts),
    'queueP95Ms', round((1000 * percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM started_at - created_at)))::numeric),
    'completionP95Ms', round((1000 * percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM completed_at - created_at)))::numeric),
    'drainMs', round(1000 * extract(epoch FROM max(completed_at) - min(created_at)))
) FROM observed;
