package cn.paperly.summary;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AihubmixSummaryClientTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void capturesProviderMetadataAndAppliesTheHigherBudgetOnlyToWriting() throws Exception {
        var sentBudgets = new ArrayList<Integer>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                int budget = json.readTree(exchange.getRequestBody()).path("max_tokens").asInt();
                synchronized (sentBudgets) { sentBudgets.add(budget); }
                var message = new LinkedHashMap<String, Object>();
                message.put("role", "assistant");
                message.put("content", budget <= 4096 ? null : """
                        {"claims":[{"id":"C1","key":"problem","text":"报告拟解决预约信息分散的问题。","evidenceIds":["1.1"]}]}
                        """);
                var body = json.writeValueAsBytes(Map.of("id", "synthetic-response", "model", "test-model",
                        "choices", List.of(Map.of("index", 0, "message", message,
                                "finish_reason", budget <= 4096 ? "length" : "stop")),
                        "usage", Map.of("prompt_tokens", 150, "completion_tokens", 4096,
                                "total_tokens", 4246, "prompt_tokens_details", Map.of("cached_tokens", 80), "completion_tokens_details", Map.of("reasoning_tokens", 3900))));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var baseline = new AihubmixSummaryClient(baseUrl, "local-test-key", Duration.ofSeconds(5), 4096);
            var changed = new AihubmixSummaryClient(baseUrl, "local-test-key", Duration.ofSeconds(5), 8192);
            var limited = baseline.call("test-model", SummaryPrompt.WRITE, "{}");
            assertThat(limited.contentChars()).isZero();
            assertThat(limited.cachedPromptTokens()).isEqualTo(80);
            assertThat(limited.responseId()).isEqualTo("synthetic-response");
            assertThat(limited.finishReason()).isEqualToIgnoringCase("length");
            assertThat(limited.completionTokens()).isEqualTo(4096);
            assertThat(limited.reasoningTokens()).isEqualTo(3900);
            assertThatThrownBy(() -> SummaryPipeline.decodeDraft(json, limited))
                    .isInstanceOf(AihubmixSummaryClient.Failure.class).hasMessage("MODEL_OUTPUT_LIMIT");

            var read = changed.call("test-model", SummaryPrompt.SELECT, "{}");
            var draft = changed.call("test-model", SummaryPrompt.WRITE, "{}");
            var verify = changed.call("test-model", SummaryPrompt.VERIFY, "{}");
            assertThat(read.maxTokens()).isEqualTo(4096);
            assertThat(verify.maxTokens()).isEqualTo(4096);
            assertThat(draft.maxTokens()).isEqualTo(8192);
            assertThat(draft.finishReason()).isEqualToIgnoringCase("stop");
            assertThat(SummaryPipeline.decodeDraft(json, draft).claims()).hasSize(1);
            synchronized (sentBudgets) { assertThat(sentBudgets).containsExactly(4096, 4096, 8192, 4096); }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void distinguishesEmptyStopAndTruncatedJsonFromValidOutput() {
        var empty = new AihubmixSummaryClient.Response(null, 20, 10, "STOP", "id", null, 4096, 0);
        var truncated = new AihubmixSummaryClient.Response("{\"claims\":[]}", 20, 4096, "LENGTH", "id", null, 4096, 13);
        var filter = new AihubmixSummaryClient.Response(null, 20, 10, "content_filter", "id", null, 4096, 0);
        assertThat(empty.outputFailure()).isEqualTo("MODEL_EMPTY_CONTENT");
        assertThat(truncated.outputFailure()).isEqualTo("MODEL_OUTPUT_LIMIT");
        assertThat(filter.outputFailure()).isEqualTo("MODEL_RESPONSE_FILTERED");
    }
}
