package cn.paperly.report.revision;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static cn.paperly.report.revision.ReportComparison.*;
import static cn.paperly.report.revision.RevisionAssessment.*;
import static org.assertj.core.api.Assertions.*;

class RevisionEvidenceTest {
    private static Passage passage(int version, String id, String section, String text) {
        return new Passage("v" + version + "/" + id, version, section, id, text);
    }

    @Test
    void checksLiteralDeletionAcrossSectionsAndReturnsTheActualOldPassage() {
        var old = passage(1, "1.1", "背景", "系统保证永不丢失数据");
        var changed = passage(2, "3.1", "方案", old.text());
        var deleted = passage(2, "3.1", "方案", "系统定期校验数据库备份");
        String instruction = "删除“系统保证永不丢失数据”";
        var requirement = new Requirement("R1", List.of(new Origin("advisor", "导师意见", instruction)), instruction, 1);
        var moved = align(List.of(old), List.of(changed));
        assertThat(moved).extracting(Change::type).containsExactly("MOVED");
        assertThat(checkLiteralDeletion(requirement, moved, List.of(changed)).orElseThrow().status()).isEqualTo(Status.NOT_IMPLEMENTED);
        var result = checkLiteralDeletion(requirement, align(List.of(old), List.of(deleted)), List.of(deleted)).orElseThrow();
        assertThat(result.status()).isEqualTo(Status.IMPLEMENTED);
        assertThat(result.before()).containsExactly(old);
        assertThat(result.after()).isEmpty();
    }

    @Test
    void keepsUnchangedCounterevidenceAndRejectsReferencesOutsideTheCandidateSet() {
        var old = passage(1, "2.1", "目标", "系统要求所有学生晚上十二时提交");
        var same = passage(2, "2.1", "目标", old.text());
        var extra = passage(2, "3.1", "方案", "允许通过手机查看状态");
        String request = "删除晚上十二时提交的要求";
        var r = new Requirement("R1", List.of(new Origin("advisor", "导师意见", request)), request, 1);
        var choices = retrieve(request, align(List.of(old), List.of(same, extra)), 8);
        assertThat(choices).contains(new Candidate(old, same, "UNCHANGED"));
        var evidence = new Evidence(r, choices);
        var forged = new Judgment(r.id(), Status.NOT_IMPLEMENTED, "新版仍保留", List.of(old.id()), List.of("v3/2.1"));
        assertThat(validate(evidence, forged).status()).isEqualTo(Status.INSUFFICIENT_EVIDENCE);
        var supported = new Judgment(r.id(), Status.NOT_IMPLEMENTED, "新版仍保留", List.of(old.id()), List.of(same.id()));
        assertThat(validate(evidence, supported).after()).containsExactly(same);
    }

    @Test
    void deduplicatesExactRequirementsOnSameVersionAndKeepsSourcesWithOriginalSpans() throws Exception {
        UUID base = UUID.randomUUID();
        var version = new RevisionContext.Version(base, 1, null, null, "test", "试验");
        var input = new RevisionContext.Input(version, null, List.of(version), List.of(
                new RevisionContext.Source("group", "答辩组意见", base, "请张小四补充对照组。"),
                new RevisionContext.Source("panel", "评委意见", base, "应补充对照组。")));
        var assessment = new RevisionAssessment(new ObjectMapper(), (prompt, payload) -> {
            assertThat(payload).doesNotContain("张小四").contains("请＊＊＊补充对照组");
            return """
                    {"requirements":[{"sourceId":"group","quote":"请＊＊＊补充对照组","requirement":"补充对照组"},
                                     {"sourceId":"panel","quote":"补充对照组","requirement":"补充对照组"}],
                     "noActionSourceIds":[]}
                    """;
        }, List.of("张小四"));
        assertThat(assessment.split(input)).singleElement().satisfies(r -> {
            assertThat(r.text()).isEqualTo("补充对照组");
            assertThat(r.origins()).extracting(Origin::quote).containsExactly("请张小四补充对照组", "补充对照组");
        });
    }
}
