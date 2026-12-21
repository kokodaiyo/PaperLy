package cn.paperly.summary;

import cn.paperly.documents.ReportSummaryText;
import cn.paperly.documents.ReportSummaryText.Paragraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SummaryPromptTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void selectsTheSchoolTemplateContentAndPreservesTheWorkPlanRows() throws Exception {
        var paragraphs = new ReportSummaryText().read(Path.of(System.getProperty("paperly.report.initial-template")));
        assertThat(paragraphs.stream().map(Paragraph::sectionId).distinct().toList())
                .containsExactly("1", "2", "3", "4", "5", "6");
        assertThat(paragraphs).extracting(Paragraph::id).doesNotHaveDuplicates();
        assertThat(paragraphs.stream().filter(p -> "3".equals(p.sectionId())).map(Paragraph::text))
                .anyMatch(text -> text.contains("强化学习反馈"));
        assertThat(paragraphs.stream().filter(p -> "6".equals(p.sectionId())).map(Paragraph::text))
                .allMatch(text -> text.contains("拟开展工作：") && text.contains("预期效果：") && !text.contains("2026.11"));
        assertThat(paragraphs).extracting(Paragraph::text)
                .noneMatch(text -> text.contains("2025111111") || text.contains("有效沟通技巧") || text.contains("小红"));
    }

    @Test
    void preservesTheAdjacentLimitationAndTheContradictionEvenWhenSelectionOmitsBoth() throws Exception {
        var corpus = List.of(paragraph("2.1", "本项目已完成预约页面原型。"),
                paragraph("2.2", "后端接口尚未开发。"),
                paragraph("5.1", "本项目的预约页面原型尚未制作。"));
        var pipeline = pipeline("""
                {"groups":[{"category":"coreFunctions","anchorId":"2.1","contextIds":[],"relevance":3,"specificity":2,"context":2}]}
                """, """
                {"claims":[{"id":"C1","key":"completedFunctions","text":"本项目已完成预约页面原型。","evidenceIds":["2.1"]}]}
                """);
        var output = pipeline.run("model", corpus, new SummaryPipeline.Observer() {});
        assertThat(output.excerpts().get(0).passages()).extracting(SummaryPipeline.ParagraphRef::paragraphId)
                .containsExactly("2.1", "2.2");
        assertThat(output.items()).isEmpty();
        assertThat(output.metrics().rejectedByRules()).isOne();
    }

    @Test
    void verifierReceivesUnselectedOriginalTextAndCannotWriteAnAnswer() throws Exception {
        var paragraphs = List.of(paragraph("2.1", "本项目拟实现预约功能。"),
                paragraph("5.1", "已有原型由其他团队提供，本项目尚未开始开发。"));
        List<SummaryPipeline.Exchange> exchanges = new ArrayList<>();
        var pipeline = pipeline("""
                {"groups":[{"category":"coreFunctions","anchorId":"2.1","contextIds":[],"relevance":3,"specificity":2,"context":2}]}
                """, """
                {"claims":[{"id":"C1","key":"plannedFunctions","text":"计划支持师生双方登录预约。","evidenceIds":["2.1"]}]}
                """, """
                {"verdicts":[{"id":"C1","verdict":"INSUFFICIENT"}]}
                """);
        var output = pipeline.run("model", paragraphs, new SummaryPipeline.Observer() {
            @Override public void exchange(SummaryPipeline.Exchange exchange) { exchanges.add(exchange); }
        });
        assertThat(exchanges).extracting(SummaryPipeline.Exchange::stage).containsExactly("select", "write", "verify");
        assertThat(exchanges.get(2).request()).contains("已有原型由其他团队提供");
        assertThat(output.items()).isEmpty();
        assertThat(output.excerpts()).hasSize(1);
    }

    @Test
    void preservesStandalonePlannedModalityInThePreviouslyAmbiguousFixture() throws Exception {
        var corpus = List.of(paragraph("2.1",
                "本项目拟实现排班查询功能，用于统一收集申请与对应的状态记录，并为工作人员提供按场景查询的入口。"));
        var pipeline = pipeline("""
                {"groups":[{"category":"coreFunctions","anchorId":"2.1","contextIds":[],"relevance":3,"specificity":2,"context":2}]}
                """, """
                {"claims":[
                   {"id":"C1","key":"plannedFunctions","text":"本项目拟实现排班查询功能。","evidenceIds":["2.1"]},
                   {"id":"C2","key":"plannedFunctions","text":"该功能用于统一收集申请与对应的状态记录。","evidenceIds":["2.1"]},
                   {"id":"C3","key":"plannedFunctions","text":"该功能为工作人员提供按场景查询的入口。","evidenceIds":["2.1"]}
                ]}
                """, """
                {"verdicts":[{"id":"C1","verdict":"SUPPORTED"}]}
                """);
        var result = pipeline.run("model", corpus, new SummaryPipeline.Observer() {});
        assertThat(result.items()).extracting(SummaryPipeline.Item::text).containsExactly("本项目拟实现排班查询功能。");
        assertThat(result.metrics().rejectedByRules()).isEqualTo(2);
    }

    @Test
    void ranksWithinEachCategoryAndKeepsOnlyTwoRelevantCoreEvidenceGroups() throws Exception {
        var paragraphs = List.of(paragraph("1.1", "本课题面向场地预约时常遇到的排期冲突。"),
                paragraph("1.2", "背景资料提到预约研究。"),
                paragraph("2.1", "本项目拟实现预约和取消。"),
                paragraph("3.1", "计划以固定名额控制预约数量。"),
                paragraph("6.1", "预期交付可验证预约冲突的演示原型。"));
        var pipeline = pipeline("""
                {"groups":[
                  {"category":"coreFunctions","anchorId":"1.2","contextIds":[],"relevance":1,"specificity":2,"context":2},
                  {"category":"coreFunctions","anchorId":"3.1","contextIds":[],"relevance":2,"specificity":1,"context":1},
                  {"category":"coreFunctions","anchorId":"6.1","contextIds":[],"relevance":3,"specificity":1,"context":2},
                  {"category":"coreFunctions","anchorId":"2.1","contextIds":[],"relevance":3,"specificity":2,"context":2},
                  {"category":"problem","anchorId":"1.1","contextIds":[],"relevance":2,"specificity":1,"context":2}
                ]}
                """, """
                {"claims":[]}
                """);
        var output = pipeline.run("model", paragraphs, new SummaryPipeline.Observer() {});
        assertThat(output.excerpts()).extracting(SummaryPipeline.Excerpt::category)
                .containsExactly("problem", "coreFunctions", "coreFunctions");
        assertThat(output.excerpts().subList(1, 3)).extracting(e -> e.passages().get(0).paragraphId())
                .containsExactly("2.1", "6.1");
    }

    @Test
    void rejectsUnknownIdsAndExtraneousJsonFields() {
        var paragraphs = List.of(paragraph("2.1", "本项目拟实现预约功能。"));
        var selection = pipeline("""
                {"groups":[{"category":"coreFunctions","anchorId":"9.9","contextIds":[],"relevance":3,"specificity":2,"context":2}]}
                """);
        assertThatThrownBy(() -> selection.run("model", paragraphs, new SummaryPipeline.Observer() {}))
                .isInstanceOf(IOException.class).hasMessage("MODEL_INVALID_RESPONSE");

        var verdict = pipeline("""
                {"groups":[{"category":"coreFunctions","anchorId":"2.1","contextIds":[],"relevance":3,"specificity":2,"context":2}]}
                """, """
                {"claims":[{"id":"C1","key":"plannedFunctions","text":"计划实现预约功能。","evidenceIds":["2.1"]}]}
                """, """
                {"verdicts":[{"id":"C1","verdict":"SUPPORTED","text":"替换了原句"}]}
                """);
        assertThatThrownBy(() -> verdict.run("model", paragraphs, new SummaryPipeline.Observer() {}))
                .isInstanceOf(IOException.class).hasMessage("MODEL_INVALID_RESPONSE");
    }

    private SummaryPipeline pipeline(String... responses) {
        var values = List.of(responses).iterator();
        return new SummaryPipeline(json, (model, prompt, payload) ->
                new AihubmixSummaryClient.Response(values.next(), 0, 0));
    }

    private static Paragraph paragraph(String id, String text) { return new Paragraph(id, id.substring(0, 1), "章节", text); }
}
