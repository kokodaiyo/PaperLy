package cn.paperly.summary;

import cn.paperly.documents.ReportSummaryText.Paragraph;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class SummaryPipeline {
    private static final Map<String, String> CLAIM_CATEGORY = Map.of(
            "problem", "problem", "plannedFunctions", "coreFunctions", "completedFunctions", "coreFunctions",
            "technicalApproach", "technicalApproach", "expectedOutcome", "expectedOutcome");
    static final List<String> CATEGORIES = List.of("problem", "coreFunctions", "technicalApproach", "expectedOutcome");
    enum Delivery { BULK, STAGED }
    private static final List<String> CLAIM_KEYS = List.of("problem", "plannedFunctions", "completedFunctions",
            "technicalApproach", "expectedOutcome");
    private static final Pattern LIMITED_PROGRESS = Pattern.compile(
            "尚未|仍未|暂未|未完成|未实现|未开发|未接入|待开发|仅|原型|试运行|模拟数据|计划|拟");
    private static final Pattern COMPLETION = Pattern.compile(
            "已(?:经|基本)?(?:完成|实现|上线|部署|交付|支持|通过|验证|具备|达到)|现已|完成了|成功实现|目前(?:支持|可用)");
    private static final Pattern FUTURE = Pattern.compile("(?<!模|仿|比|虚|草)拟|计划|预期|预计|后续|准备(?:开发|实现|采用|交付)|将(?:要|来|为|对|通过|使用|构建|统一|基于|实现|采用|开发|提供|交付)|目标(?:是|为)|旨在");
    private static final Pattern EXPLICIT_LIMIT = Pattern.compile("尚未|仍未|暂未|未确定|未完成|未实现|未开发|未接入|尚在|仅在");
    private static final Pattern OWN_COMPLETION = Pattern.compile("^本(?:项目|课题|系统)(?:目前|现)?已(?:经)?完成(.+)$");
    private static final Pattern NEGATION = Pattern.compile("尚未|仍未|暂未|未完成|未实现|未开发|待开发|未制作|计划|拟");
    private static final Pattern OTHER_WORK = Pattern.compile("参考文献|他人|团队|第三方|已有研究|已有系统|此前研究");
    private static final Pattern SENTENCE = Pattern.compile("[^。！？!?\r\n]+[。！？!?]*");
    private static final Pattern CLAUSE_SEPARATOR = Pattern.compile("[，,。；;！？!?\\n]+");
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(?:[.,][0-9]+)*(?:[%％])?");
    private static final Pattern PRIVATE_CONTENT = Pattern.compile(
            "(?:姓名|学号|导师评语|课程成绩|指导老师)\\s*[:：]|[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}");
    private static final int MAX_TOTAL_TEXT = 32_000;
    private static final int MAX_PARAGRAPHS = 500;
    private static final int MAX_CONTEXT_IDS = 5;
    private static final int MAX_CLAIMS = 10;
    private static final int MAX_SUMMARY_LENGTH = 250;

    @FunctionalInterface
    interface Model {
        AihubmixSummaryClient.Response call(String model, String instructions, String payload) throws IOException;
    }

    interface Observer {
        default void evidence(List<Excerpt> excerpts) throws IOException {}
        default void evidence(List<Excerpt> excerpts, List<String> selectedCategories) throws IOException { evidence(excerpts); }
        default void exchange(Exchange exchange) {}
    }

    record Exchange(String stage, double elapsedMs, String request, AihubmixSummaryClient.Response response, String errorCode) {}
    record ParagraphRef(String paragraphId, String section, String text) {}
    record Excerpt(String category, List<ParagraphRef> passages) {}
    record Item(String key, String text, List<String> sections, List<ParagraphRef> evidence) {}
    record Metrics(int proposed, int checked, int accepted, int rejectedByRules) {}
    record Output(List<Excerpt> excerpts, List<Item> items, String errorCode, Metrics metrics) {}

    private record Candidate(String category, String anchorId, List<String> contextIds,
                             Integer relevance, Integer specificity, Integer context) {
        int score() { return relevance + specificity + context; }
    }
    private record Selection(List<Candidate> groups) {}
    record Claim(String id, String key, String text, List<String> evidenceIds) {}
    record Draft(List<Claim> claims) {}
    private record Verdict(String id, String verdict) {}
    private record Verification(List<Verdict> verdicts) {}

    private final ObjectMapper json;
    private final Model model;
    private final Delivery delivery;

    SummaryPipeline(ObjectMapper json, Model model) {
        this(json, model, Delivery.BULK);
    }

    SummaryPipeline(ObjectMapper json, Model model, Delivery delivery) {
        this.json = json;
        this.model = model;
        this.delivery = delivery;
    }

    Output run(String version, List<Paragraph> paragraphs, Observer observer) throws IOException {
        return run(version, paragraphs, List.of(), observer);
    }

    Output run(String version, List<Paragraph> paragraphs, List<Excerpt> previousEvidence, Observer observer)
            throws IOException {
        return run(version, paragraphs, previousEvidence,
                delivery == Delivery.BULK && previousEvidence != null && !previousEvidence.isEmpty() ? CATEGORIES : List.of(), observer);
    }

    Output run(String version, List<Paragraph> paragraphs, List<Excerpt> previousEvidence,
               List<String> previouslySelected, Observer observer) throws IOException {
        if (paragraphs.isEmpty()) throw new AihubmixSummaryClient.Failure("REPORT_TEXT_UNAVAILABLE");
        if (paragraphs.size() > MAX_PARAGRAPHS
                || paragraphs.stream().mapToLong(p -> p.text().length()).sum() > MAX_TOTAL_TEXT)
            throw new AihubmixSummaryClient.Failure("REPORT_TEXT_TOO_LONG");
        Map<String, Paragraph> originals = index(paragraphs);
        // A completed empty category is different from a category not selected yet.
        boolean reusable = previouslySelected != null && CATEGORIES.containsAll(previouslySelected)
                && previousEvidence != null && (previousEvidence.isEmpty() || matchesOriginal(previousEvidence, originals))
                && previousEvidence.stream().allMatch(e -> previouslySelected.contains(e.category()));
        List<Excerpt> excerpts = reusable ? List.copyOf(previousEvidence) : List.of();
        var selected = new LinkedHashSet<>(reusable ? previouslySelected : List.<String>of());
        List<List<String>> batches = delivery == Delivery.STAGED
                ? List.of(List.of("problem"), CATEGORIES.subList(1, CATEGORIES.size())) : List.of(CATEGORIES);
        for (var batch : batches) {
            var pending = batch.stream().filter(category -> !selected.contains(category)).toList();
            if (pending.isEmpty()) continue;
            var selection = call(Selection.class, delivery == Delivery.BULK ? "select" : "select-" + pending.get(0),
                    delivery == Delivery.BULK ? SummaryPrompt.SELECT : SummaryPrompt.SELECT_BATCH, version,
                    delivery == Delivery.BULK ? Map.of("paragraphs", paragraphs)
                            : Map.of("paragraphs", paragraphs, "categories", pending), observer);
            if (selection.groups() == null || selection.groups().stream()
                    .anyMatch(group -> group == null || group.category() == null || !pending.contains(group.category()))) throw invalid();
            var cumulative = new ArrayList<>(excerpts);
            cumulative.addAll(evidence(selection, paragraphs, originals));
            excerpts = List.copyOf(cumulative);
            selected.addAll(pending);
            // Commit the validated cumulative snapshot before starting the next selection call.
            observer.evidence(excerpts, List.copyOf(selected));
        }
        if (excerpts.isEmpty()) return empty(excerpts, "SUMMARY_NO_EVIDENCE", 0, 0, 0);

        var draft = call(Draft.class, "write", SummaryPrompt.WRITE, version, Map.of("evidence", excerpts), observer);
        List<Claim> candidates = eligible(draft, excerpts, originals, paragraphs);
        int proposed = draft.claims().size();
        int rejectedByRules = proposed - candidates.size();
        if (candidates.isEmpty()) return empty(excerpts, "SUMMARY_NOT_SUPPORTED", proposed, 0, rejectedByRules);

        // Full original paragraphs remain available in this stage, including conflicting passages
        // that were absent from the selection and passages the draft did not cite.
        var verification = call(Verification.class, "verify", SummaryPrompt.VERIFY, version,
                Map.of("claims", candidates, "paragraphs", paragraphs), observer);
        Set<String> supported = supported(verification, candidates);
        var accepted = candidates.stream().filter(c -> supported.contains(c.id())).toList();
        if (accepted.isEmpty()) return empty(excerpts, "SUMMARY_NOT_SUPPORTED", proposed, candidates.size(), rejectedByRules);
        var metrics = new Metrics(proposed, candidates.size(), accepted.size(), rejectedByRules);
        if (accepted.stream().mapToInt(c -> length(c.text())).sum() > MAX_SUMMARY_LENGTH)
            return new Output(excerpts, List.of(), "SUMMARY_TOO_LONG", metrics);
        List<Excerpt> evidenceForDisplay = excerpts;
        var items = accepted.stream().sorted(Comparator.comparingInt(c -> CLAIM_KEYS.indexOf(c.key())))
                .map(c -> item(c, originals, evidenceForDisplay)).toList();
        return new Output(excerpts, items, null, metrics);
    }

    private <T> T call(Class<T> type, String stage, String prompt, String version, Object payload, Observer observer)
            throws IOException {
        String request = json.writeValueAsString(payload);
        long start = System.nanoTime();
        AihubmixSummaryClient.Response response = null;
        String code = null;
        try {
            response = model.call(version, prompt, request);
            return decodeResponse(json, response, type);
        } catch (AihubmixSummaryClient.Failure failure) {
            code = failure.code();
            throw failure;
        } catch (IOException | RuntimeException error) {
            code = "MODEL_INVALID_RESPONSE";
            throw invalid();
        } finally {
            observer.exchange(new Exchange(stage, (System.nanoTime() - start) / 1_000_000.0,
                    request, response, code));
        }
    }

    static Draft decodeDraft(ObjectMapper json, AihubmixSummaryClient.Response response) throws IOException {
        return decodeResponse(json, response, Draft.class);
    }

    private static <T> T decodeResponse(ObjectMapper json, AihubmixSummaryClient.Response response, Class<T> type)
            throws IOException {
        String failure = response.outputFailure();
        if (failure != null) throw new AihubmixSummaryClient.Failure(failure);
        return SummaryPrompt.decode(json, response.content(), type);
    }

    private static boolean matchesOriginal(List<Excerpt> excerpts, Map<String, Paragraph> originals) {
        return excerpts != null && !excerpts.isEmpty() && excerpts.stream().allMatch(excerpt ->
                excerpt != null && excerpt.category() != null && CATEGORIES.contains(excerpt.category())
                        && excerpt.passages() != null && !excerpt.passages().isEmpty()
                        && excerpt.passages().stream().allMatch(passage -> {
                            if (passage == null) return false;
                            var original = originals.get(passage.paragraphId());
                            return original != null && reference(original).equals(passage);
                        }));
    }

    private static Map<String, Paragraph> index(List<Paragraph> paragraphs) throws IOException {
        var result = new LinkedHashMap<String, Paragraph>();
        for (var paragraph : paragraphs) {
            if (result.putIfAbsent(paragraph.id(), paragraph) != null) throw invalid();
        }
        return result;
    }

    private static List<Excerpt> evidence(Selection selection, List<Paragraph> paragraphs, Map<String, Paragraph> originals)
            throws IOException {
        if (selection.groups() == null || selection.groups().size() > 16) throw invalid();
        for (var group : selection.groups()) {
            if (group == null || group.category() == null || !CATEGORIES.contains(group.category()) || !originals.containsKey(group.anchorId())
                    || group.contextIds() == null || group.contextIds().size() > MAX_CONTEXT_IDS
                    || !originals.keySet().containsAll(group.contextIds()) || !between(group.relevance(), 3)
                    || !between(group.specificity(), 2) || !between(group.context(), 2)) throw invalid();
        }
        var result = new ArrayList<Excerpt>();
        for (String category : CATEGORIES) {
            var usedAnchors = new HashSet<String>();
            var ranked = selection.groups().stream().filter(group -> category.equals(group.category()) && group.relevance() >= 2 && group.context() > 0)
                    .sorted(Comparator.comparingInt(Candidate::score).reversed()
                            .thenComparing(group -> !preferred(category, originals.get(group.anchorId()).sectionId()))
                            .thenComparingInt(group -> paragraphs.indexOf(originals.get(group.anchorId()))))
                    .toList();
            int count = 0;
            for (var group : ranked) {
                if (!usedAnchors.add(group.anchorId())) continue;
                var ids = new LinkedHashSet<>(group.contextIds());
                ids.add(group.anchorId());
                if ("coreFunctions".equals(category)) addNearbyRestrictions(paragraphs, originals.get(group.anchorId()), ids);
                var passages = paragraphs.stream().filter(p -> ids.contains(p.id())).map(SummaryPipeline::reference).toList();
                result.add(new Excerpt(category, passages));
                if (++count == 2) break;
            }
        }
        return List.copyOf(result);
    }

    private static boolean between(Integer value, int max) { return value != null && value >= 0 && value <= max; }

    private static boolean preferred(String category, String section) {
        return switch (category) {
            case "problem" -> Set.of("1", "2").contains(section);
            case "coreFunctions" -> Set.of("2", "5", "6").contains(section);
            case "technicalApproach" -> "3".equals(section);
            case "expectedOutcome" -> Set.of("2", "6").contains(section);
            default -> false;
        };
    }

    private static void addNearbyRestrictions(List<Paragraph> paragraphs, Paragraph anchor, Set<String> ids) {
        int index = paragraphs.indexOf(anchor);
        for (int i = Math.max(0, index - 1); i < Math.min(paragraphs.size(), index + 2); i++) {
            var neighbor = paragraphs.get(i);
            if (neighbor.sectionId().equals(anchor.sectionId()) && LIMITED_PROGRESS.matcher(neighbor.text()).find())
                ids.add(neighbor.id());
        }
    }

    private static List<Claim> eligible(Draft draft, List<Excerpt> excerpts, Map<String, Paragraph> originals,
                                        List<Paragraph> document) throws IOException {
        if (draft.claims() == null || draft.claims().size() > MAX_CLAIMS) throw invalid();
        var ids = new HashSet<String>();
        var candidates = new ArrayList<Claim>();
        var texts = new HashSet<String>();
        for (var claim : draft.claims()) {
            if (claim == null || claim.id() == null || !claim.id().matches("C[1-9][0-9]?") || !ids.add(claim.id())
                    || claim.key() == null || !CLAIM_CATEGORY.containsKey(claim.key())
                    || claim.text() == null || claim.text().isBlank() || claim.evidenceIds() == null
                    || claim.evidenceIds().isEmpty() || claim.evidenceIds().size() > MAX_CONTEXT_IDS) throw invalid();
            String text = claim.text().strip();
            String category = CLAIM_CATEGORY.get(claim.key());
            Set<String> offered = new HashSet<>();
            excerpts.stream().filter(e -> e.category().equals(category))
                    .forEach(e -> e.passages().forEach(p -> offered.add(p.paragraphId())));
            if (!offered.containsAll(claim.evidenceIds()) || length(text) > MAX_SUMMARY_LENGTH
                    || SENTENCE.matcher(text).results().count() != 1 || PRIVATE_CONTENT.matcher(text).find()
                    || !numbersBackedByEvidence(text, claim.evidenceIds(), originals)
                    || dropsFutureQualification(claim, text, originals)) continue;
            if ("completedFunctions".equals(claim.key()) || COMPLETION.matcher(text).find()) {
                if (!"completedFunctions".equals(claim.key()) || !explicitCompletion(text, claim.evidenceIds(), originals, document)) continue;
            }
            if (texts.add(text)) candidates.add(new Claim(claim.id(), claim.key(), text,
                    List.copyOf(new LinkedHashSet<>(claim.evidenceIds()))));
        }
        return List.copyOf(candidates);
    }

    private static boolean dropsFutureQualification(Claim claim, String text, Map<String, Paragraph> originals) {
        if (!Set.of("plannedFunctions", "technicalApproach", "expectedOutcome").contains(claim.key())
                || FUTURE.matcher(text).find() || EXPLICIT_LIMIT.matcher(text).find()) return false;
        return claim.evidenceIds().stream().map(originals::get).allMatch(paragraph ->
                "6".equals(paragraph.sectionId()) || (FUTURE.matcher(paragraph.text()).find()
                        && !COMPLETION.matcher(paragraph.text()).find() && !EXPLICIT_LIMIT.matcher(paragraph.text()).find()));
    }

    private static boolean numbersBackedByEvidence(String text, List<String> ids, Map<String, Paragraph> originals) {
        var supported = new HashSet<String>();
        ids.stream().map(originals::get).flatMap(p -> NUMBER.matcher(p.text()).results())
                .map(match -> match.group().replace('％', '%')).forEach(supported::add);
        return NUMBER.matcher(text).results().map(match -> match.group().replace('％', '%')).allMatch(supported::contains);
    }

    private static boolean explicitCompletion(String text, List<String> ids, Map<String, Paragraph> originals,
                                              List<Paragraph> document) {
        String sentence = text.replaceFirst("^报告称[：:]?\\s*", "");
        var completion = OWN_COMPLETION.matcher(sentence.replaceFirst("[。！？!?]+$", ""));
        if (!completion.matches() || NEGATION.matcher(sentence).find() || OTHER_WORK.matcher(sentence).find()) return false;
        boolean literal = ids.stream().map(originals::get).filter(p -> !"6".equals(p.sectionId()))
                .anyMatch(p -> SENTENCE.matcher(p.text()).results().anyMatch(match -> sentence.equals(match.group().strip())));
        if (!literal) return false;
        String scope = comparable(completion.group(1));
        if (scope.isBlank()) return false;
        // Flag an explicitly negated statement about the same literal scope anywhere in the report.
        return document.stream().flatMap(p -> CLAUSE_SEPARATOR.splitAsStream(p.text()))
                .noneMatch(clause -> comparable(clause).contains(scope) && NEGATION.matcher(clause).find());
    }

    private static String comparable(String text) { return text.replaceAll("[\\s的]", ""); }

    private static Set<String> supported(Verification verification, List<Claim> candidates) throws IOException {
        if (verification.verdicts() == null || verification.verdicts().size() != candidates.size()) throw invalid();
        var remaining = new HashSet<>(candidates.stream().map(Claim::id).toList());
        var accepted = new HashSet<String>();
        for (var verdict : verification.verdicts()) {
            if (verdict == null || !remaining.remove(verdict.id()) || verdict.verdict() == null) throw invalid();
            switch (verdict.verdict()) {
                case "SUPPORTED" -> accepted.add(verdict.id());
                case "INSUFFICIENT", "CONTRADICTED" -> { }
                default -> throw invalid();
            }
        }
        return accepted;
    }

    private static Item item(Claim claim, Map<String, Paragraph> originals, List<Excerpt> excerpts) {
        var ids = new LinkedHashSet<>(claim.evidenceIds());
        if ("completedFunctions".equals(claim.key())) {
            // Keep limitations with an otherwise supported literal completion statement.
            excerpts.stream().filter(e -> "coreFunctions".equals(e.category())
                            && e.passages().stream().anyMatch(p -> claim.evidenceIds().contains(p.paragraphId())))
                    .flatMap(e -> e.passages().stream()).filter(p -> LIMITED_PROGRESS.matcher(p.text()).find())
                    .forEach(p -> ids.add(p.paragraphId()));
        }
        List<ParagraphRef> refs = ids.stream().map(originals::get).map(SummaryPipeline::reference).toList();
        return new Item(claim.key(), claim.text(), refs.stream().map(ParagraphRef::section).distinct().toList(), refs);
    }

    private static ParagraphRef reference(Paragraph paragraph) {
        return new ParagraphRef(paragraph.id(), paragraph.sectionTitle(), paragraph.text());
    }

    private static int length(String text) {
        return (int) text.codePoints().filter(cp -> !Character.isWhitespace(cp) && !Character.isSpaceChar(cp)).count();
    }

    private static Output empty(List<Excerpt> excerpts, String code, int proposed, int checked, int rejected) {
        return new Output(excerpts, List.of(), code, new Metrics(proposed, checked, 0, rejected));
    }

    private static AihubmixSummaryClient.Failure invalid() {
        return new AihubmixSummaryClient.Failure("MODEL_INVALID_RESPONSE");
    }
}
