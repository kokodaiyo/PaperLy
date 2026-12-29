package cn.paperly.report.revision;

import cn.paperly.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.*;

@Repository
class RevisionContext {
    record Version(UUID id, int number, UUID word, UUID pdf, String sha256, String topic) {}
    record Source(String id, String label, UUID base, String text) {}
    record Input(Version target, UUID publication, List<Version> bases, List<Source> sources) {}
    private record Task(UUID report, String type, UUID publication, UUID locked, boolean eligible) {}
    private record Prior(UUID id, String decision, String comment) {}

    private final JdbcTemplate jdbc;
    RevisionContext(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    void lockTask(UUID version, UUID advisor) {
        // Match the report-then-profile lock order in AdvisorReviews and ReportPreparation.
        var report = jdbc.queryForList("""
                SELECT r.id FROM student_report r JOIN report_version v ON r.id = v.report_id
                JOIN student_profile p ON p.user_id = r.student_id WHERE v.id = ? AND p.advisor_id = ?
                FOR UPDATE OF r
                """, UUID.class, version, advisor).stream().findFirst().orElseThrow(RevisionContext::notFound);
        if (jdbc.queryForList("""
                SELECT p.user_id FROM student_report r JOIN student_profile p ON p.user_id = r.student_id
                WHERE r.id = ? AND p.advisor_id = ? FOR UPDATE OF p
                """, UUID.class, report, advisor).isEmpty()) throw notFound();
    }

    Input resolve(UUID taskId, UUID advisor) {
        var task = jdbc.query("""
                SELECT r.id, v.task_type, v.source_publication_id, d.locked_report_version_id,
                    (v.lifecycle = 'OPEN' AND NOT EXISTS (SELECT 1 FROM defense_round c
                        WHERE c.student_id = r.student_id AND c.state = 'CORRECTING')
                     AND (v.source_publication_id IS NULL OR
                          (d.current_publication_id = v.source_publication_id AND d.state = 'PUBLISHED'
                           AND pub.outcome IN ('PASS_WITH_REVISION', 'FAIL')))) AS eligible
                FROM report_version v JOIN student_report r ON r.id=v.report_id
                JOIN student_profile p ON p.user_id=r.student_id JOIN app_user advisor ON advisor.id=p.advisor_id
                LEFT JOIN defense_round d ON d.id=v.source_defense_round_id AND d.student_id=r.student_id
                LEFT JOIN defense_result_publication pub ON pub.id=d.current_publication_id
                WHERE v.id=? AND advisor.id=? AND advisor.enabled AND advisor.role='TEACHER'
                """, (rs,i) -> new Task(rs.getObject(1,UUID.class),rs.getString(2),rs.getObject(3,UUID.class),
                rs.getObject(4,UUID.class),rs.getBoolean(5)),taskId,advisor).stream().findFirst()
                .orElseThrow(RevisionContext::notFound);
        if (!task.eligible()) return null;
        Version target = version(task.report(), taskId);
        var sources = new ArrayList<Source>();
        var bases = new LinkedHashMap<UUID,Version>();
        var prior = jdbc.query("""
                SELECT v.id,w.decision,w.comment FROM report_version v JOIN report_review w ON w.version_id=v.id
                WHERE v.report_id=? AND v.number<? AND v.lifecycle='REVIEWED' AND v.task_type=?
                  AND v.source_publication_id IS NOT DISTINCT FROM ?::uuid
                ORDER BY v.number DESC LIMIT 1
                """,(rs,i)->new Prior(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3)),
                task.report(),target.number(),task.type(),task.publication()).stream().findFirst();
        prior.filter(p -> "CHANGES_REQUESTED".equals(p.decision()) && p.comment()!=null && !p.comment().isBlank())
                .ifPresent(p -> {
                    Version base = version(task.report(),p.id());
                    bases.put(base.id(),base);
                    sources.add(new Source("advisor","第"+base.number()+"版导师意见",base.id(),p.comment()));
                });
        if (task.publication()!=null) {
            Version base = version(task.report(),task.locked());
            bases.put(base.id(),base);
            String group = jdbc.queryForObject("SELECT group_opinion FROM defense_result_publication WHERE id=?",String.class,task.publication());
            sources.add(new Source("group","答辩组综合意见",base.id(),group));
            sources.addAll(jdbc.query("""
                    SELECT teacher_name,comment FROM defense_publication_score WHERE publication_id=?
                    ORDER BY leader DESC,teacher_id
                    """,(rs,i)-> new Source("panel"+(i+1),rs.getString(1)+"的答辩意见",base.id(),rs.getString(2)),task.publication()));
        }
        return sources.isEmpty() ? null : new Input(target,task.publication(),List.copyOf(bases.values()),List.copyOf(sources));
    }

    private Version version(UUID report, UUID id) {
        return jdbc.queryForObject("""
                SELECT v.id, v.number, v.word_file_id, v.pdf_file_id, f.sha256, v.snapshot #>> '{data,basicInfo,topic}'
                FROM report_version v JOIN report_file f ON f.id=v.word_file_id WHERE v.report_id=? AND v.id=?
                """,(rs,i)->new Version(rs.getObject(1,UUID.class),rs.getInt(2),rs.getObject(3,UUID.class),
                rs.getObject(4,UUID.class),rs.getString(5),rs.getString(6)),report,id);
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "TASK_NOT_FOUND", "审核任务不存在或当前无权访问");
    }
}
