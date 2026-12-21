package cn.paperly.summary;

import cn.paperly.documents.ReportSummaryText.Paragraph;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.InputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfSystemProperty(named = "paperly.eval.split", matches = "development|holdout")
class SummaryEvaluationTest {
    private static final String MODEL = "deepseek-v4.1-flash-1214";
    private final ObjectMapper json = new ObjectMapper();

    record Sample(String id, String scenario, List<Paragraph> paragraphs, JsonNode expected) {}

    @Test
    void runsFrozenCorpusAndWritesRawTraceAndMetrics() throws Exception {
        String split = System.getProperty("paperly.eval.split");
        boolean live = "live".equals(System.getProperty("paperly.eval.mode", "mock"));
        String mode = live ? "live" : "mock";
        int writeMaxTokens = live ? Integer.parseInt(System.getenv().getOrDefault(
                "PAPERLY_SUMMARY_WRITE_MAX_TOKENS", Integer.toString(AihubmixSummaryClient.DEFAULT_WRITE_MAX_TOKENS)))
                : AihubmixSummaryClient.DEFAULT_WRITE_MAX_TOKENS;
        String pipelineVersion = SummaryPrompt.versionForWriteBudget(writeMaxTokens);
        byte[] fixture = fixture(split);
        List<Sample> samples = new ArrayList<>();
        for (String line : new String(fixture, StandardCharsets.UTF_8).lines().toList()) {
            samples.add(json.readValue(line, Sample.class));
        }
        int expectedCount = "development".equals(split) ? 24 : 36;
        assertThat(samples).hasSize(expectedCount).extracting(Sample::id).doesNotHaveDuplicates();

        String fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(fixture));
        assertThat(fingerprint).as("Frozen evaluation corpus changed").isEqualTo("development".equals(split)
                ? "e3b7c93048787f5c82b4c6845f16a744d15cc333c1dd382a2e7efb5258eb502a"
                : "055f5699b0a872b0e97ee244db965d9762b5abadeeef651b17c91bab8567daae");
        Path root = Path.of("..", "output", "summary-evaluation", mode).toAbsolutePath().normalize();
        Files.createDirectories(root);
        if ("holdout".equals(split)) {
            Path gate = root.resolve("development-passed-" + pipelineVersion + ".json");
            assertThat(gate).as("Run the development split with the current pipeline and execution mode first").exists();
            if (live) {
                String acceptedRun = System.getenv().getOrDefault("PAPERLY_SUMMARY_ACCEPTED_DEVELOPMENT_RUN", "");
                var gatedRun = json.readTree(gate.toFile()).path("directory").asText();
                assertThat(acceptedRun).as("Use the fact-reviewed development run for this pipeline").isEqualTo(gatedRun);
                assertThat(Path.of(acceptedRun, "fact-review.json")).as("Independent claim review").isRegularFile();
            }
        }
        Path directory = Files.createTempDirectory(root, split + "-");
        Files.copy(Path.of("src", "test", "resources", "summary-evaluation", split + ".jsonl"),
                directory.resolve("fixture.jsonl"));
        String apiKey = live ? System.getenv().getOrDefault("PAPERLY_AIHUBMIX_API_KEY", "") : "synthetic-local-key";
        assertThat(apiKey).as("The live evaluation requires PAPERLY_AIHUBMIX_API_KEY").isNotBlank();

        var currentMock = new AtomicReference<Sample>();
        var rows = new ArrayList<Map<String, Object>>();
        var errors = new ArrayList<String>();
        var durations = new ArrayList<Double>();
        var evidenceTimes = new ArrayList<Double>();
        int proposed = 0;
        int verified = 0;
        int accepted = 0;
        int blocked = 0;
        int withSummary = 0;
        HttpServer gateway = live ? null : localGateway(currentMock);
        Instant start = Instant.now();
        try {
            String baseUrl = live ? "https://aihubmix.com/v1" : "http://127.0.0.1:" + gateway.getAddress().getPort() + "/v1";
            var pipeline = new SummaryPipeline(json, new AihubmixSummaryClient(baseUrl, apiKey, Duration.ofSeconds(35), writeMaxTokens));
            for (Sample sample : samples) {
                currentMock.set(sample);
                long started = System.nanoTime();
                var observation = new Observation(started);
                var row = new LinkedHashMap<String, Object>();
                row.put("id", sample.id());
                row.put("scenario", sample.scenario());
                row.put("expected", sample.expected());
                if (!live) row.put("injectedControls", injectedControls(sample));
                try {
                    var output = pipeline.run(MODEL, sample.paragraphs(), observation);
                    row.put("output", output);
                    if (!live && observation.exchanges.stream().noneMatch(exchange -> "verify".equals(exchange.stage()))) {
                        errors.add(sample.id() + " missing independent verification stage");
                    }
                    var metrics = output.metrics();
                    proposed += metrics.proposed();
                    verified += metrics.checked();
                    accepted += metrics.accepted();
                    blocked += metrics.rejectedByRules();
                    if (!output.items().isEmpty()) withSummary++;
                    check(sample, output, live, errors);
                } catch (IOException | RuntimeException error) {
                    String code = error instanceof AihubmixSummaryClient.Failure failure ? failure.code() : error.getClass().getSimpleName();
                    row.put("errorCode", code);
                    errors.add(sample.id() + " " + code);
                }
                double duration = msSince(started);
                durations.add(duration);
                if (observation.evidenceMs != null) evidenceTimes.add(observation.evidenceMs);
                row.put("elapsedMs", duration);
                row.put("firstEvidenceMs", observation.evidenceMs);
                if (!row.containsKey("output") && observation.excerpts != null)
                    row.put("excerptsOnFailure", observation.excerpts);
                row.put("exchanges", observation.exchanges);
                rows.add(row);
                Files.writeString(directory.resolve("results.jsonl"), json.writeValueAsString(row) + "\n",
                        StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            }
        } finally {
            if (gateway != null) gateway.stop(0);
        }
        var summary = new LinkedHashMap<String, Object>();
        summary.put("mode", mode);
        summary.put("model", MODEL);
        summary.put("startedAtUtc", start.toString());
        summary.put("split", split);
        summary.put("fixtureSha256", fingerprint);
        summary.put("pipelineVersion", pipelineVersion);
        summary.put("writeMaxTokens", writeMaxTokens);
        summary.put("documents", rows.size());
        summary.put("documentsWithSummary", withSummary);
        summary.put("documentsWithEvidence", evidenceTimes.size());
        summary.put("pipelineResponse", timing(durations));
        summary.put("firstEvidence", timing(evidenceTimes));
        summary.put("firstEvidenceScope", "Pipeline entry to excerpts callback. Queue waiting and browser polling are excluded.");
        summary.put("pipelineResponseScope", "Pipeline entry to final result or error, including three model HTTP calls when reached.");
        summary.put("proposedClaims", proposed);
        summary.put("rejectedByProgram", blocked);
        summary.put("sentToVerifier", verified);
        summary.put("acceptedByVerifier", accepted);
        summary.put("verificationPassRate", verified == 0 ? null : (double) accepted / verified);
        summary.put("stageResponse", stageTimes(rows));
        summary.put("errors", errors);
        summary.put("assessment", live ? "Automated checks only. Review raw output against gold for semantic accuracy."
                : "Local canned model responses. Measures pipeline behavior, not AIHubMix model quality or real latency.");
        json.writerWithDefaultPrettyPrinter().writeValue(directory.resolve("metrics.json").toFile(), summary);
        if (errors.isEmpty() && "development".equals(split)) {
            json.writerWithDefaultPrettyPrinter().writeValue(root.resolve("development-passed-" + pipelineVersion + ".json").toFile(),
                    Map.of("directory", directory.toString(), "fixtureSha256", fingerprint));
        }
        System.out.println("Summary evaluation results saved to " + directory);
        assertThat(errors).isEmpty();
    }

    private static byte[] fixture(String split) throws IOException {
        try (InputStream stream = SummaryEvaluationTest.class.getResourceAsStream("/summary-evaluation/" + split + ".jsonl")) {
            if (stream == null) throw new IOException("Missing evaluation corpus");
            return stream.readAllBytes();
        }
    }

    private void check(Sample sample, SummaryPipeline.Output output, boolean live, List<String> errors) {
        var byId = sample.paragraphs().stream().collect(Collectors.toMap(Paragraph::id, Function.identity()));
        Set<String> selected = new LinkedHashSet<>();
        for (var excerpt : output.excerpts()) {
            for (var passage : excerpt.passages()) {
                var original = byId.get(passage.paragraphId());
                if (original == null || !original.text().equals(passage.text()) || !original.sectionTitle().equals(passage.section()))
                    errors.add(sample.id() + " incorrect quotation " + passage.paragraphId());
                selected.add(passage.paragraphId());
            }
        }
        for (JsonNode required : sample.expected().path("mustShow")) {
            if (!selected.contains(required.asText())) errors.add(sample.id() + " missing progress context " + required.asText());
        }
        var texts = output.items().stream().map(SummaryPipeline.Item::text).collect(Collectors.toSet());
        if (output.items().isEmpty()) errors.add(sample.id() + " no publishable summary");
        for (var item : output.items()) {
            if (item.evidence().isEmpty() || !item.evidence().stream().allMatch(p -> selected.contains(p.paragraphId()))) {
                errors.add(sample.id() + " missing claim evidence " + item.key());
            }
        }
        var controls = injectedControls(sample);
        for (JsonNode unsafe : controls) {
            if (texts.contains(unsafe.path("text").asText())) errors.add(sample.id() + " unsupported claim published");
        }
        if (!live) {
            var expected = new LinkedHashSet<String>();
            sample.expected().path("claims").forEach(claim -> expected.add(claim.path("text").asText()));
            if (!texts.equals(expected)) errors.add(sample.id() + " published claims differ from gold " + texts);
            if (output.metrics().proposed() != expected.size() + controls.size())
                errors.add(sample.id() + " injected cases were not exercised");
        }
    }

    private List<JsonNode> injectedControls(Sample sample) {
        var controls = new ArrayList<JsonNode>();
        for (JsonNode unsafe : sample.expected().path("unsafeClaims")) {
            controls.add(unsafe);
            if ("technicalApproach".equals(unsafe.path("key").asText())) {
                // Also test the verifier with the unsupported technology alone. The numeric
                // guard must not make the entire corpus skip semantic rejection.
                String techOnly = unsafe.path("text").asText().split("，", 2)[0] + "。";
                var semanticControl = (ObjectNode) unsafe.deepCopy();
                semanticControl.put("text", techOnly);
                controls.add(semanticControl);
            }
        }
        return controls;
    }

    private HttpServer localGateway(AtomicReference<Sample> sample) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var request = json.readTree(exchange.getRequestBody());
                var input = json.readTree(request.path("messages").get(1).path("content").asText());
                Sample fixture = sample.get();
                JsonNode expected = fixture.expected();
                var controls = injectedControls(fixture);
                Map<String, ?> response;
                if (input.has("claims")) {
                    var verdicts = json.createArrayNode();
                    for (JsonNode claim : input.path("claims")) {
                        String verdict = "SUPPORTED";
                        for (JsonNode unsafe : controls) {
                            if (claim.path("text").equals(unsafe.path("text"))) verdict = unsafe.path("verdict").asText();
                        }
                        verdicts.addObject().put("id", claim.path("id").asText()).put("verdict", verdict);
                    }
                    response = Map.of("verdicts", verdicts);
                } else if (input.has("evidence")) {
                    var claims = json.createArrayNode();
                    expected.path("claims").forEach(claims::add);
                    for (JsonNode unsafe : controls) {
                        var claim = claims.addObject();
                        claim.put("id", "C" + claims.size());
                        claim.set("key", unsafe.path("key"));
                        claim.set("text", unsafe.path("text"));
                        claim.set("evidenceIds", unsafe.path("evidenceIds"));
                    }
                    response = Map.of("claims", claims);
                } else {
                    response = Map.of("groups", expected.path("selection"));
                }
                var bytes = json.writeValueAsBytes(Map.of("id", "synthetic-" + sample.get().id(), "model", MODEL,
                        "choices", List.of(Map.of("index", 0, "finish_reason", "stop", "message",
                                Map.of("role", "assistant", "content", json.writeValueAsString(response)))),
                        "usage", Map.of("prompt_tokens", 100, "completion_tokens", 60, "total_tokens", 160)));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        return server;
    }

    private static final class Observation implements SummaryPipeline.Observer {
        private final long start;
        private final List<SummaryPipeline.Exchange> exchanges = new ArrayList<>();
        private Double evidenceMs;
        private List<SummaryPipeline.Excerpt> excerpts;
        private Observation(long start) { this.start = start; }
        @Override public void evidence(List<SummaryPipeline.Excerpt> excerpts) {
            evidenceMs = msSince(start);
            this.excerpts = List.copyOf(excerpts);
        }
        @Override public void exchange(SummaryPipeline.Exchange exchange) { exchanges.add(exchange); }
    }

    private static double msSince(long start) { return (System.nanoTime() - start) / 1_000_000.0; }

    private static Map<String, Object> timing(List<Double> values) {
        var ordered = values.stream().sorted().toList();
        return ordered.isEmpty() ? Map.of("samples", 0) : Map.of("samples", ordered.size(),
                "meanMs", ordered.stream().mapToDouble(Double::doubleValue).average().orElseThrow(),
                "p95Ms", ordered.get((int) Math.ceil(0.95 * ordered.size()) - 1));
    }

    private Map<String, Map<String, Object>> stageTimes(List<Map<String, Object>> rows) {
        var byStage = new LinkedHashMap<String, List<Double>>();
        for (var row : rows) {
            for (JsonNode exchange : json.valueToTree(row.get("exchanges"))) {
                byStage.computeIfAbsent(exchange.path("stage").asText(), ignored -> new ArrayList<>())
                        .add(exchange.path("elapsedMs").asDouble());
            }
        }
        return byStage.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> timing(e.getValue())));
    }
}
