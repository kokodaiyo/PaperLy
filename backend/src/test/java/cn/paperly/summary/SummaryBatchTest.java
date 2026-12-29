package cn.paperly.summary;

import cn.paperly.documents.ReportSummaryText.Paragraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class SummaryBatchTest {
    private final ObjectMapper json = new ObjectMapper();
    private final List<Paragraph> corpus = List.of(
            new Paragraph("1.1", "1", "立题依据", "预约排期经常发生冲突。"),
            new Paragraph("2.1", "2", "内容目标", "本项目拟实现预约功能。"),
            new Paragraph("2.2", "2", "内容目标", "后端接口尚未开发。"));

    private static String group(String category, String id) {
        return "{\"category\":\"" + category + "\",\"anchorId\":\"" + id
                + "\",\"contextIds\":[],\"relevance\":3,\"specificity\":2,\"context\":2}";
    }
    private static AihubmixSummaryClient.Response response(String value) {
        return new AihubmixSummaryClient.Response(value, 10, 5);
    }

    @Test
    void commitsTheFirstValidatedOriginalBeforeTheSecondSelectionStarts() throws Exception {
        var snapshots = new ArrayList<List<SummaryPipeline.Excerpt>>();
        var categories = new ArrayList<List<String>>();
        var calls = new AtomicInteger();
        var pipeline = new SummaryPipeline(json, (version, prompt, payload) -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                assertThat(json.readTree(payload).path("categories").toString()).isEqualTo("[\"problem\"]");
                return response("{\"groups\":[" + group("problem", "1.1") + "]}");
            }
            // This assertion runs while remaining evidence selection is still pending.
            assertThat(snapshots).hasSize(call == 2 ? 1 : 2);
            assertThat(snapshots.get(0).get(0).passages().get(0).text()).isEqualTo(corpus.get(0).text());
            if (call == 2) {
                assertThat(payload).contains("后端接口尚未开发");
                return response("{\"groups\":[" + group("coreFunctions", "2.1") + "]}");
            }
            return response("{\"claims\":[]}");
        }, SummaryPipeline.Delivery.STAGED);
        var output = pipeline.run("model", corpus, new SummaryPipeline.Observer() {
            @Override public void evidence(List<SummaryPipeline.Excerpt> excerpts, List<String> selected) {
                snapshots.add(excerpts);
                categories.add(selected);
            }
        });
        assertThat(calls).hasValue(3);
        assertThat(categories).containsExactly(List.of("problem"), SummaryPipeline.CATEGORIES);
        assertThat(output.excerpts().get(1).passages()).extracting(SummaryPipeline.ParagraphRef::paragraphId)
                .containsExactly("2.1", "2.2");
    }

    @Test
    void resumesOnlyPendingCategoriesEvenWhenTheFirstCategoryWasEmpty() throws Exception {
        var calls = new AtomicInteger();
        var pipeline = new SummaryPipeline(json, (version, prompt, payload) -> {
            calls.incrementAndGet();
            var input = json.readTree(payload);
            if (input.has("categories")) {
                assertThat(input.path("categories").toString()).doesNotContain("problem");
                return response("{\"groups\":[" + group("coreFunctions", "2.1") + "]}");
            }
            return response("{\"claims\":[]}");
        }, SummaryPipeline.Delivery.STAGED);
        var output = pipeline.run("model", corpus, List.of(), List.of("problem"), new SummaryPipeline.Observer() {});
        assertThat(output.excerpts()).hasSize(1);
        assertThat(calls).hasValue(2);
    }

    @Test
    void aLaterFailureLeavesTheDeliveredSnapshotAndRetryDoesNotSelectItAgain() throws Exception {
        var snapshots = new ArrayList<List<SummaryPipeline.Excerpt>>();
        var calls = new AtomicInteger();
        var pipeline = new SummaryPipeline(json, (version, prompt, payload) -> {
            if (calls.incrementAndGet() == 1) return response("{\"groups\":[" + group("problem", "1.1") + "]}");
            throw new AihubmixSummaryClient.Failure("MODEL_TIMEOUT");
        }, SummaryPipeline.Delivery.STAGED);
        assertThatThrownBy(() -> pipeline.run("model", corpus, new SummaryPipeline.Observer() {
            @Override public void evidence(List<SummaryPipeline.Excerpt> excerpts) { snapshots.add(excerpts); }
        })).hasMessage("MODEL_TIMEOUT");
        assertThat(snapshots).hasSize(1);
        var retry = new SummaryPipeline(json, (version, prompt, payload) -> {
            assertThat(json.readTree(payload).path("categories").toString()).doesNotContain("problem");
            return response(payload.contains("\"categories\"") ? "{\"groups\":[]}" : "{\"claims\":[]}");
        }, SummaryPipeline.Delivery.STAGED);
        assertThat(retry.run("model", corpus, snapshots.get(0), List.of("problem"), new SummaryPipeline.Observer() {}).excerpts())
                .isEqualTo(snapshots.get(0));
    }

    @Test
    void rejectsWrongCategoryOrPositionBeforePublishingAndStopsWhenCommitIsRejected() {
        for (String invalid : List.of(group("coreFunctions", "2.1"), group("problem", "9.9"))) {
            var snapshots = new ArrayList<List<SummaryPipeline.Excerpt>>();
            var pipeline = new SummaryPipeline(json, (v, p, input) -> response("{\"groups\":[" + invalid + "]}"), SummaryPipeline.Delivery.STAGED);
            assertThatThrownBy(() -> pipeline.run("model", corpus, new SummaryPipeline.Observer() {
                @Override public void evidence(List<SummaryPipeline.Excerpt> excerpts) { snapshots.add(excerpts); }
            })).isInstanceOf(IOException.class).hasMessage("MODEL_INVALID_RESPONSE");
            assertThat(snapshots).isEmpty();
        }
        var calls = new AtomicInteger();
        var pipeline = new SummaryPipeline(json, (v, p, input) -> {
            calls.incrementAndGet();
            return response("{\"groups\":[" + group("problem", "1.1") + "]}");
        }, SummaryPipeline.Delivery.STAGED);
        assertThatThrownBy(() -> pipeline.run("model", corpus, new SummaryPipeline.Observer() {
            @Override public void evidence(List<SummaryPipeline.Excerpt> excerpts) throws IOException {
                throw new AihubmixSummaryClient.Failure("WORKER_TIMEOUT");
            }
        })).hasMessage("WORKER_TIMEOUT");
        assertThat(calls).hasValue(1);
    }

    @Test
    void rechecksSavedEvidenceAgainstTheLockedOriginalAndSeparatesCacheVersions() throws Exception {
        var stale = List.of(new SummaryPipeline.Excerpt("problem", List.of(
                new SummaryPipeline.ParagraphRef("1.1", "立题依据", "来自其他版本"))));
        var calls = new AtomicInteger();
        var pipeline = new SummaryPipeline(json, (v, p, input) -> {
            calls.incrementAndGet();
            return response("{\"groups\":[]}");
        }, SummaryPipeline.Delivery.STAGED);
        assertThat(pipeline.run("model", corpus, stale, SummaryPipeline.CATEGORIES, new SummaryPipeline.Observer() {}).excerpts()).isEmpty();
        assertThat(calls).hasValue(2);
        assertThat(SummaryPrompt.versionForDelivery(8192, SummaryPipeline.Delivery.BULK))
                .isEqualTo(SummaryPrompt.versionForWriteBudget(8192))
                .isNotEqualTo(SummaryPrompt.versionForDelivery(8192, SummaryPipeline.Delivery.STAGED));
    }
}
