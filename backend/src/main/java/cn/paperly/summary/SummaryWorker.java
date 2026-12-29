package cn.paperly.summary;

import cn.paperly.documents.DocumentException;
import cn.paperly.documents.ReportSummaryText;
import cn.paperly.files.ReportFiles;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "paperly.summary.worker-enabled", havingValue = "true")
class SummaryWorker {
    static final String QUEUE = "paperly.defense-summary.jobs";
    private static final Logger log = LoggerFactory.getLogger(SummaryWorker.class);

    private final SummaryJobs jobs;
    private final ReportFiles files;
    private final RabbitTemplate rabbit;
    private final SummaryPipeline pipeline;
    private final SummaryPipeline stagedPipeline;
    private final String promptVersion;
    private final String stagedPromptVersion;
    private final ReportSummaryText extractor = new ReportSummaryText();

    SummaryWorker(SummaryJobs jobs, ReportFiles files, ObjectMapper json, RabbitTemplate rabbit,
                  @Value("${paperly.summary.base-url}") String baseUrl,
                  @Value("${paperly.summary.api-key}") String apiKey,
                  @Value("${paperly.summary.timeout-seconds}") int timeoutSeconds,
                  @Value("${paperly.summary.write-max-tokens}") int writeMaxTokens) {
        if (timeoutSeconds < 1 || timeoutSeconds > 60)
            throw new IllegalArgumentException("Summary model timeout must be 1 to 60 seconds");
        this.jobs = jobs;
        this.files = files;
        this.rabbit = rabbit;
        this.promptVersion = SummaryPrompt.versionForWriteBudget(writeMaxTokens);
        this.stagedPromptVersion = SummaryPrompt.versionForDelivery(writeMaxTokens, SummaryPipeline.Delivery.STAGED);
        var client = new AihubmixSummaryClient(baseUrl, apiKey, Duration.ofSeconds(timeoutSeconds), writeMaxTokens);
        this.pipeline = new SummaryPipeline(json, client);
        this.stagedPipeline = new SummaryPipeline(json, client, SummaryPipeline.Delivery.STAGED);
    }

    @Bean
    Queue summaryQueue() {
        return QueueBuilder.durable(QUEUE).quorum().build();
    }

    @Scheduled(fixedDelayString = "${paperly.summary.dispatch-ms:1000}")
    void dispatch() {
        jobs.expire();
        for (UUID id : jobs.reserveDispatch()) {
            try {
                rabbit.convertAndSend(QUEUE, id.toString());
            } catch (RuntimeException error) {
                log.warn("Summary dispatch unavailable");
                return;
            }
        }
    }

    @RabbitListener(queues = QUEUE, concurrency = "${paperly.summary.concurrency:2}")
    public void receive(String body) {
        UUID id;
        try {
            id = UUID.fromString(body);
        } catch (IllegalArgumentException error) {
            throw new AmqpRejectAndDontRequeueException("Invalid summary job identifier");
        }
        SummaryJobs.Claim claim = jobs.claim(id);
        if (claim != null) process(claim);
    }

    private void process(SummaryJobs.Claim claim) {
        Path directory = null;
        SummaryPipeline.Output output = null;
        String errorCode = null;
        var observation = new JobObservation(claim);
        try {
            if (!promptVersion.equals(claim.prompt()) && !stagedPromptVersion.equals(claim.prompt())) {
                errorCode = "PROMPT_VERSION_CHANGED";
            } else {
                directory = Files.createTempDirectory("paperly-summary-");
                Path word = directory.resolve("report.docx");
                long extractionStart = System.nanoTime();
                files.copyVerified(claim.wordFileId(), word);
                var paragraphs = extractor.read(word);
                if (!jobs.extracted(claim, (System.nanoTime() - extractionStart) / 1_000_000))
                    throw new AihubmixSummaryClient.Failure("WORKER_TIMEOUT");
                var selectedPipeline = stagedPromptVersion.equals(claim.prompt()) ? stagedPipeline : pipeline;
                output = selectedPipeline.run(claim.model(), paragraphs, claim.previousEvidence(), claim.selectedCategories(), observation);
            }
        } catch (AihubmixSummaryClient.Failure error) {
            errorCode = error.code();
        } catch (DocumentException error) {
            errorCode = "REPORT_TEXT_UNAVAILABLE";
        } catch (IOException | RuntimeException error) {
            errorCode = observation.calls == 0 ? "REPORT_TEXT_UNAVAILABLE" : "SUMMARY_WORKER_FAILURE";
        } finally {
            if (directory != null) {
                try {
                    Files.deleteIfExists(directory.resolve("report.docx"));
                    Files.deleteIfExists(directory);
                } catch (IOException error) {
                    log.warn("Cannot remove temporary Word for summary id={}", claim.id());
                }
            }
        }
        jobs.complete(claim, output, errorCode, observation.usage());
        if (errorCode != null) log.warn("Summary failed id={} code={}", claim.id(), errorCode);
    }

    private final class JobObservation implements SummaryPipeline.Observer {
        private final SummaryJobs.Claim claim;
        private int calls;
        private double modelMillis;
        private Integer promptTokens;
        private Integer completionTokens;
        private boolean tokensComplete = true;
        private Integer cachedPromptTokens;
        private boolean cacheUsageComplete = true;

        private JobObservation(SummaryJobs.Claim claim) { this.claim = claim; }

        @Override public void evidence(java.util.List<SummaryPipeline.Excerpt> excerpts, java.util.List<String> selectedCategories) throws IOException {
            if (!jobs.saveEvidence(claim, excerpts, selectedCategories)) throw new AihubmixSummaryClient.Failure("WORKER_TIMEOUT");
        }

        @Override public void exchange(SummaryPipeline.Exchange exchange) {
            calls++;
            modelMillis += exchange.elapsedMs();
            if (exchange.response() == null || exchange.response().promptTokens() == null
                    || exchange.response().completionTokens() == null) tokensComplete = false;
            if (exchange.response() == null || exchange.response().cachedPromptTokens() == null) cacheUsageComplete = false;
            if (exchange.response() != null) {
                var response = exchange.response();
                promptTokens = add(promptTokens, response.promptTokens());
                completionTokens = add(completionTokens, response.completionTokens());
                cachedPromptTokens = add(cachedPromptTokens, response.cachedPromptTokens());
                if (exchange.errorCode() != null) {
                    log.warn("Summary model response rejected id={} stage={} code={} finish={} responseId={} " +
                                    "contentChars={} promptTokens={} completionTokens={} reasoningTokens={} maxTokens={} elapsedMs={}",
                            claim.id(), exchange.stage(), exchange.errorCode(), response.finishReason(),
                            response.responseId(), response.contentChars(), response.promptTokens(),
                            response.completionTokens(), response.reasoningTokens(), response.maxTokens(),
                            Math.round(exchange.elapsedMs()));
                }
            }
        }

        private SummaryJobs.Usage usage() {
            return calls == 0 ? null : new SummaryJobs.Usage(Math.round(modelMillis), promptTokens, completionTokens, calls,
                    tokensComplete, cachedPromptTokens, cacheUsageComplete);
        }

        private Integer add(Integer previous, Integer next) {
            if (next == null) return previous;
            return previous == null ? next : (int) Math.min(Integer.MAX_VALUE, (long) previous + next);
        }
    }
}
