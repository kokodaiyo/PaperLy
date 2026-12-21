package cn.paperly.summary;

import cn.paperly.documents.ReportSummaryText.Paragraph;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfSystemProperty(named = "paperly.eval.write-replay", matches = "true|validate")
class SummaryWriteReplayTest {
    private static final String MODEL = "deepseek-v4.1-flash-1214";
    private static final String SOURCE_RUN = "development-6090897820504330893";
    private static final List<String> AFFECTED = List.of("development-02-04", "development-05-01");
    private static final String CONTROL = "development-02-03";
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void comparesWritingBudgetsOnTheFrozenSyntheticFailuresAndControl() throws Exception {
        Path root = Path.of("..", "output", "summary-evaluation", "live").toAbsolutePath().normalize();
        Path original = root.resolve(SOURCE_RUN).resolve("results.jsonl");
        Map<String, String> requests = frozenWriteRequests(original);
        assertThat(requests.keySet()).containsExactly("development-02-04", "development-05-01", CONTROL);
        if ("validate".equals(System.getProperty("paperly.eval.write-replay"))) return;
        String apiKey = System.getenv().getOrDefault("PAPERLY_AIHUBMIX_API_KEY", "");
        assertThat(apiKey).as("The AIHubMix key must be supplied through the process environment").isNotBlank();
        Path directory = Files.createTempDirectory(root, "write-replay-");
        Path output = directory.resolve("results.jsonl");
        var failures = new ArrayList<String>();
        for (var sample : requests.entrySet()) {
            List<Integer> budgets = AFFECTED.contains(sample.getKey())
                    ? List.of(4096, AihubmixSummaryClient.DEFAULT_WRITE_MAX_TOKENS)
                    : List.of(AihubmixSummaryClient.DEFAULT_WRITE_MAX_TOKENS);
            for (int maxTokens : budgets) {
                String errorCode = null;
                AihubmixSummaryClient.Response response = null;
                int draftClaims = 0;
                long start = System.nanoTime();
                try {
                    var client = new AihubmixSummaryClient("https://aihubmix.com/v1", apiKey, Duration.ofSeconds(35), maxTokens);
                    response = client.call(MODEL, SummaryPrompt.WRITE, sample.getValue());
                    var draft = SummaryPipeline.decodeDraft(json, response);
                    draftClaims = draft.claims() == null ? 0 : draft.claims().size();
                    if (draftClaims == 0) errorCode = "NO_DRAFT_CLAIMS";
                } catch (AihubmixSummaryClient.Failure error) {
                    errorCode = error.code();
                } catch (IOException error) {
                    errorCode = "MODEL_INVALID_RESPONSE";
                }
                var row = new LinkedHashMap<String, Object>();
                row.put("id", sample.getKey());
                row.put("model", MODEL);
                row.put("stage", "write");
                row.put("sourceRun", SOURCE_RUN);
                row.put("elapsedMs", (System.nanoTime() - start) / 1_000_000.0);
                row.put("request", sample.getValue());
                row.put("maxTokens", maxTokens);
                row.put("response", response);
                row.put("errorCode", errorCode);
                row.put("draftClaims", draftClaims);
                Files.writeString(output, json.writeValueAsString(row) + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                System.out.printf("%s budget=%d finish=%s completion=%s reasoning=%s chars=%d error=%s%n",
                        sample.getKey(), maxTokens, response == null ? null : response.finishReason(),
                        response == null ? null : response.completionTokens(),
                        response == null ? null : response.reasoningTokens(),
                        response == null ? 0 : response.contentChars(), errorCode);
                if (AihubmixSummaryClient.DEFAULT_WRITE_MAX_TOKENS == maxTokens && errorCode != null)
                    failures.add(sample.getKey() + " " + errorCode);
            }
        }
        System.out.println("Summary write replay saved to " + output);
        assertThat(failures).isEmpty();
    }

    private Map<String, String> frozenWriteRequests(Path original) throws IOException {
        var requested = new ArrayList<>(AFFECTED);
        requested.add(CONTROL);
        var saved = new LinkedHashMap<String, String>();
        try (var lines = Files.lines(original, StandardCharsets.UTF_8)) {
            var iterator = lines.iterator();
            while (iterator.hasNext()) {
                JsonNode row = json.readTree(iterator.next());
                String id = row.path("id").asText();
                if (!requested.contains(id)) continue;
                for (JsonNode exchange : row.path("exchanges")) {
                    if ("write".equals(exchange.path("stage").asText()))
                        saved.put(id, exchange.path("request").asText());
                }
            }
        }
        var ordered = new LinkedHashMap<String, String>();
        Map<String, Map<String, Paragraph>> source = frozenParagraphs();
        for (String id : requested) {
            String request = saved.get(id);
            if (request == null) throw new IOException("Missing prior synthetic write request " + id);
            var evidence = json.readTree(request).path("evidence");
            if (!evidence.isArray() || evidence.isEmpty()) throw new IOException("Invalid synthetic evidence " + id);
            // Replay requests are allowed only from the frozen synthetic development corpus.
            for (JsonNode group : evidence) {
                for (JsonNode passage : group.path("passages")) {
                    var paragraph = source.get(id).get(passage.path("paragraphId").asText());
                    if (paragraph == null || !paragraph.text().equals(passage.path("text").asText())
                            || !paragraph.sectionTitle().equals(passage.path("section").asText()))
                        throw new IOException("Replay evidence does not match the synthetic sample " + id);
                }
            }
            // Rebuild the whitelisted request so unrelated fields cannot be sent from the old trace.
            var groups = new ArrayList<SummaryPipeline.Excerpt>();
            for (JsonNode group : evidence) {
                var passages = new ArrayList<SummaryPipeline.ParagraphRef>();
                for (JsonNode passage : group.path("passages")) {
                    var paragraph = source.get(id).get(passage.path("paragraphId").asText());
                    passages.add(new SummaryPipeline.ParagraphRef(paragraph.id(), paragraph.sectionTitle(), paragraph.text()));
                }
                String category = group.path("category").asText();
                if (!List.of("problem", "coreFunctions", "technicalApproach", "expectedOutcome").contains(category)
                        || passages.isEmpty()) throw new IOException("Invalid replay category " + id);
                groups.add(new SummaryPipeline.Excerpt(category, List.copyOf(passages)));
            }
            ordered.put(id, json.writeValueAsString(Map.of("evidence", groups)));
        }
        return ordered;
    }

    private Map<String, Map<String, Paragraph>> frozenParagraphs() throws IOException {
        var corpus = new LinkedHashMap<String, Map<String, Paragraph>>();
        try (var file = getClass().getResourceAsStream("/summary-evaluation/development.jsonl")) {
            if (file == null) throw new IOException("Missing frozen development corpus");
            for (String line : new String(file.readAllBytes(), StandardCharsets.UTF_8).lines().toList()) {
                var sample = json.readValue(line, SummaryEvaluationTest.Sample.class);
                corpus.put(sample.id(), sample.paragraphs().stream()
                        .collect(Collectors.toMap(Paragraph::id, p -> p)));
            }
        }
        return corpus;
    }
}
