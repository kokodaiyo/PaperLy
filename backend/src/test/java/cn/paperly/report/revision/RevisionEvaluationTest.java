package cn.paperly.report.revision;

import cn.paperly.ai.AihubmixChat;
import cn.paperly.files.ReportFiles;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import static cn.paperly.report.revision.ReportComparison.*;
import static cn.paperly.report.revision.RevisionAssessment.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in benchmark. The live mode sends only the frozen synthetic fixtures to the configured gateway. */
@EnabledIfSystemProperty(named = "paperly.revision.eval", matches = "mock|live")
class RevisionEvaluationTest {
    private static final UUID BASE = new UUID(0, 1), TARGET = new UUID(0, 2);
    private final ObjectMapper json = new ObjectMapper();
    enum Strategy { FULL_TEXT, DIFF_ONLY, TEXT_RETRIEVAL }
    record Gold(String quote, String requirement, Status label, List<String> before, List<String> after) {}
    record Sample(String id, String scenario, List<String> before, List<String> after, String opinion, List<Gold> requirements) {}
    record Run(String id, String scenario, List<Gold> expected, List<Item> items, Map<String, Set<String>> candidates,
               boolean failed, long ms, int calls, long inputTokens, long outputTokens, boolean usageComplete) {}

    @Test
    void measureFrozenSamples() throws IOException {
        boolean live = System.getProperty("paperly.revision.eval").equals("live");
        String split = System.getProperty("paperly.revision.eval.split", "holdout");
        if (!Set.of("development", "holdout").contains(split)) throw new IllegalArgumentException("Unknown split");
        String model = System.getenv().getOrDefault("PAPERLY_REVISION_CHECK_MODEL", "deepseek-v4.1-flash-1214");
        AihubmixChat client = null;
        if (live) {
            String key = System.getenv("PAPERLY_AIHUBMIX_API_KEY");
            if (key == null || key.isBlank()) throw new IllegalStateException("PAPERLY_AIHUBMIX_API_KEY is required");
            client = new AihubmixChat(System.getenv().getOrDefault("PAPERLY_SUMMARY_BASE_URL", "https://aihubmix.com/v1"),
                    key, Duration.ofSeconds(35));
        }
        byte[] fixture;
        try (var in = getClass().getResourceAsStream("/revision-evaluation/" + split + ".jsonl")) {
            fixture = Objects.requireNonNull(in).readAllBytes();
        }
        var samples = new ArrayList<Sample>();
        for (String line : new String(fixture, StandardCharsets.UTF_8).lines().toList()) samples.add(json.readValue(line, Sample.class));
        String selected = System.getProperty("paperly.revision.eval.strategy", "all");
        var strategies = selected.equals("all") ? List.of(Strategy.values()) : List.of(Strategy.valueOf(selected));
        var runs = new EnumMap<Strategy, List<Run>>(Strategy.class);
        for (var strategy : strategies) runs.put(strategy, new ArrayList<>());
        // Rotate execution order on consecutive samples to reduce systematic warm-up bias.
        for (int index = 0; index < samples.size(); index++) {
            for (int offset = 0; offset < strategies.size(); offset++) {
                var strategy = strategies.get((index + offset) % strategies.size());
                runs.get(strategy).add(run(samples.get(index), strategy, client, model));
            }
        }
        var metrics = new LinkedHashMap<String, Object>();
        for (var entry : runs.entrySet()) metrics.put(entry.getKey().name(), score(entry.getValue()));
        var directory = Files.createTempDirectory(Files.createDirectories(Path.of("target", "revision-evaluation")), split + "-");
        json.writerWithDefaultPrettyPrinter().writeValue(directory.resolve("metrics.json").toFile(),
                Map.of("mode", live ? "live" : "mock", "split", split, "fixtureHash", ReportFiles.hash(fixture),
                        "pipeline", RevisionAssessment.VERSION, "model", live ? model : "synthetic", "metrics", metrics));
        json.writerWithDefaultPrettyPrinter().writeValue(directory.resolve("runs.json").toFile(), runs);
        System.out.println("Revision evaluation results: " + directory.toAbsolutePath());
        if (!live && runs.containsKey(Strategy.TEXT_RETRIEVAL)) {
            assertThat(runs.get(Strategy.TEXT_RETRIEVAL)).noneMatch(Run::failed);
            assertThat(score(runs.get(Strategy.TEXT_RETRIEVAL)).get("accuracy")).isEqualTo(1.0);
        }
    }

    private Run run(Sample sample, Strategy strategy, AihubmixChat client, String model) {
        var old = passages(1, sample.before());
        var target = passages(2, sample.after());
        var aligned = align(old, target);
        var baseVersion = new RevisionContext.Version(BASE, 1, null, null, null, null);
        var input = new RevisionContext.Input(new RevisionContext.Version(TARGET, 2, null, null, null, null),
                null, List.of(baseVersion), List.of(new RevisionContext.Source("advisor", "导师意见", BASE, sample.opinion())));
        var usage = new Usage();
        var assessment = new RevisionAssessment(json, (instructions, payload) -> {
            usage.calls++;
            if (client == null) return mock(sample, instructions, payload);
            AihubmixChat.Response response = null;
            try {
                response = client.call(model, instructions, payload, 4096);
                if (response.outputFailure() != null) throw new IOException(response.outputFailure());
                return response.content();
            } finally { usage.add(response); }
        }, List.of());
        long start = System.nanoTime();
        var candidates = new LinkedHashMap<String, Set<String>>();
        var items = new ArrayList<Item>();
        boolean failed = false;
        try {
            var requirements = assessment.split(input);
            for (int from = 0; from < requirements.size(); from += 3) {
                var batch = new ArrayList<Evidence>();
                for (var r : requirements.subList(from, Math.min(from + 3, requirements.size()))) {
                    var offered = new LinkedHashSet<String>();
                    candidates.put(r.id(), offered);
                    var exact = checkLiteralDeletion(r, aligned, target);
                    if (exact.isPresent()) {
                        items.add(exact.get());
                        addIds(offered, exact.get().before(), exact.get().after());
                        continue;
                    }
                    var pool = switch (strategy) {
                        case FULL_TEXT -> aligned.stream().map(c -> new Candidate(c.before(), c.after(), c.type())).toList();
                        case DIFF_ONLY -> retrieve(r.text(), aligned.stream().filter(c -> !c.type().equals("UNCHANGED")).toList(), 8);
                        case TEXT_RETRIEVAL -> retrieve(r.text() + " " + r.origins().get(0).quote(), aligned, 8);
                    };
                    for (var c : pool) {
                        if (c.before() != null) offered.add(c.before().id());
                        if (c.after() != null) offered.add(c.after().id());
                    }
                    batch.add(new Evidence(r, pool));
                }
                items.addAll(assessment.assess(batch));
            }
        } catch (IOException e) { failed = true; }
        return new Run(sample.id(), sample.scenario(), sample.requirements(), items, candidates, failed,
                (System.nanoTime() - start) / 1_000_000, usage.calls, usage.in, usage.out, client != null && usage.complete);
    }

    private static List<Passage> passages(int version, List<String> lines) {
        var rows = new ArrayList<Passage>();
        for (int i = 0; i < lines.size(); i++) {
            String[] row = lines.get(i).split("\\|", 3);
            rows.add(new Passage("v" + version + "/" + row[0], version, row[1], row[0], row[2]));
        }
        return rows;
    }

    private String mock(Sample sample, String instructions, String payload) throws IOException {
        if (instructions.contains("noActionSourceIds")) return json.writeValueAsString(
                new Split(sample.requirements().stream().map(g -> new Instruction("advisor", g.quote(), g.requirement())).toList(), List.of()));
        var rows = new ArrayList<Judgment>();
        for (JsonNode item : json.readTree(payload)) {
            var gold = sample.requirements().stream().filter(g -> g.requirement().equals(item.path("requirement").asText())).findFirst().orElseThrow();
            var ids = new HashSet<String>();
            for (var candidate : item.path("passages")) {
                ids.add(candidate.path("before").path("id").asText());
                ids.add(candidate.path("after").path("id").asText());
            }
            var before = gold.before().stream().filter(ids::contains).toList();
            var after = gold.after().stream().filter(ids::contains).toList();
            Status status = after.size() == gold.after().size() && before.size() == gold.before().size() ?
                    gold.label() : Status.INSUFFICIENT_EVIDENCE;
            rows.add(new Judgment(item.path("id").asText(), status, "模拟判断，使用标注中可用的证据。", before, after));
        }
        return json.writeValueAsString(new Judgments(rows));
    }

    private Map<String, Object> score(List<Run> runs) {
        int goldCount = 0, predictions = 0, matched = 0, correct = 0, decided = 0, falsePositive = 0, notComplete = 0;
        int expectedEvidence = 0, retrievedEvidence = 0, citedEvidence = 0, matchedEvidence = 0;
        var matrix = new TreeMap<String, Integer>();
        var classTotals = new EnumMap<Status, int[]>(Status.class);
        for (var status : Status.values()) classTotals.put(status, new int[3]);
        for (var run : runs) {
            predictions += run.items().size();
            var remaining = new ArrayList<>(run.items());
            for (Item item : remaining) classTotals.get(item.status())[1]++;
            for (var gold : run.expected()) {
                goldCount++;
                classTotals.get(gold.label())[0]++;
                if (gold.label() != Status.IMPLEMENTED) notComplete++;
                var expectedIds = new HashSet<>(gold.before());
                expectedIds.addAll(gold.after());
                expectedEvidence += expectedIds.size();
                Item hit = remaining.stream().filter(item -> item.requirement().origins().stream()
                        .anyMatch(origin -> origin.quote().contains(gold.quote()))).findFirst().orElse(null);
                matrix.merge(gold.label() + "/" + (hit == null ? "MISSING" : hit.status()), 1, Integer::sum);
                if (hit == null) continue;
                retrievedEvidence += expectedIds.stream().filter(run.candidates().get(hit.requirement().id())::contains).count();
                remaining.remove(hit);
                matched++;
                if (hit.status() != Status.INSUFFICIENT_EVIDENCE) decided++;
                if (hit.status() == gold.label()) {
                    correct++;
                    classTotals.get(hit.status())[2]++;
                }
                if (gold.label() != Status.IMPLEMENTED && hit.status() == Status.IMPLEMENTED) falsePositive++;
                var actual = new HashSet<String>();
                addIds(actual, hit.before(), hit.after());
                citedEvidence += actual.size();
                matchedEvidence += actual.stream().filter(expectedIds::contains).count();
            }
            for (var extra : remaining) citedEvidence += extra.before().size() + extra.after().size();
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("cases", runs.size());
        result.put("failedCases", runs.stream().filter(Run::failed).count());
        result.put("requirementF1", fraction(2 * matched, predictions + goldCount));
        result.put("accuracy", fraction(correct, goldCount));
        result.put("macroF1", classTotals.values().stream().filter(a -> a[0] + a[1] > 0)
                .mapToDouble(a -> fraction(2 * a[2], a[0] + a[1])).average().orElse(0));
        result.put("confusion", matrix);
        result.put("decidedCoverage", fraction(decided, goldCount));
        result.put("falseImplementedRate", fraction(falsePositive, notComplete));
        result.put("candidateRecall", fraction(retrievedEvidence, expectedEvidence));
        result.put("evidenceMatch", fraction(matchedEvidence, citedEvidence));
        var durations = runs.stream().map(Run::ms).sorted().toList();
        result.put("latencyP95Ms", durations.get(Math.max(0, (int) Math.ceil(durations.size() * 0.95) - 1)));
        result.put("modelCalls", runs.stream().mapToInt(Run::calls).sum());
        result.put("knownInputTokens", runs.stream().mapToLong(Run::inputTokens).sum());
        result.put("knownOutputTokens", runs.stream().mapToLong(Run::outputTokens).sum());
        result.put("usageCompleteCases", runs.stream().filter(Run::usageComplete).count());
        return result;
    }

    private static void addIds(Set<String> ids, List<Passage> before, List<Passage> after) {
        before.forEach(p -> ids.add(p.id()));
        after.forEach(p -> ids.add(p.id()));
    }

    private static double fraction(int n, int d) { return d == 0 ? 0 : (double) n / d; }

    static class Usage {
        int calls;
        long in, out;
        boolean complete = true;
        void add(AihubmixChat.Response response) {
            if (response == null || response.promptTokens() == null || response.completionTokens() == null) {
                complete = false;
            }
            if (response == null) return;
            if (response.promptTokens() != null) in += response.promptTokens();
            if (response.completionTokens() != null) out += response.completionTokens();
        }
    }
}
