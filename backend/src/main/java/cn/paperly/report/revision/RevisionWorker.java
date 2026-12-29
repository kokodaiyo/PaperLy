package cn.paperly.report.revision;

import cn.paperly.ai.AihubmixChat;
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
import java.time.Duration;
import java.util.*;

import static cn.paperly.report.revision.ReportComparison.*;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="paperly.revision.worker-enabled",havingValue="true")
class RevisionWorker {
    private static final String QUEUE="paperly.revision-check.jobs";
    private static final Logger log=LoggerFactory.getLogger(RevisionWorker.class);
    private final RevisionJobs jobs;
    private final ReportFiles files;
    private final RabbitTemplate rabbit;
    private final ObjectMapper json;
    private final AihubmixChat client;
    private final ReportSummaryText extractor=new ReportSummaryText();

    RevisionWorker(RevisionJobs jobs,ReportFiles files,RabbitTemplate rabbit,ObjectMapper json,
                   @Value("${paperly.summary.base-url}") String url,@Value("${paperly.summary.api-key}") String key,
                   @Value("${paperly.summary.timeout-seconds}") int timeout) {
        if (timeout<1 || timeout>60) throw new IllegalArgumentException("Model timeout must be 1 to 60 seconds");
        this.jobs=jobs; this.files=files; this.rabbit=rabbit; this.json=json;
        this.client=new AihubmixChat(url,key,Duration.ofSeconds(timeout));
    }

    @Bean Queue revisionCheckQueue() { return QueueBuilder.durable(QUEUE).quorum().build(); }

    @Scheduled(fixedDelayString="${paperly.revision.dispatch-ms:1000}")
    void dispatch() {
        for (var id:jobs.dispatch()) {
            try { rabbit.convertAndSend(QUEUE,id.toString()); }
            catch (RuntimeException ex) { log.warn("Revision check dispatch unavailable"); return; }
        }
    }

    @RabbitListener(queues=QUEUE,concurrency="${paperly.revision.concurrency:1}")
    void receive(String message) {
        UUID id;
        try { id=UUID.fromString(message); }
        catch (IllegalArgumentException ex) { throw new AmqpRejectAndDontRequeueException("Invalid revision check identifier"); }
        var claim=jobs.claim(id);
        if (claim==null) return;
        try { process(claim); }
        catch (RevisionJobs.Inactive ex) { jobs.fail(claim,"CONTEXT_CHANGED",false); }
        catch (AihubmixChat.Failure ex) {
            jobs.fail(claim,ex.code(),Set.of("MODEL_RATE_LIMIT","MODEL_TIMEOUT","MODEL_UNAVAILABLE",
                    "MODEL_INVALID_RESPONSE","MODEL_OUTPUT_LIMIT").contains(ex.code()));
        }
        catch (DocumentException | IOException ex) { jobs.fail(claim,"REPORT_TEXT_UNAVAILABLE",false); }
        catch (IllegalArgumentException ex) {
            jobs.fail(claim,"REPORT_TEXT_TOO_LONG".equals(ex.getMessage())?"REPORT_TEXT_TOO_LONG":"CHECK_FAILED",false);
        }
        catch (RuntimeException ex) {
            log.warn("Revision check failed id={} type={}",id,ex.getClass().getSimpleName());
            jobs.fail(claim,"CHECK_FAILED",false);
        }
    }

    private void process(RevisionJobs.Claim claim) throws IOException {
        var input=jobs.active(claim);
        long start = System.nanoTime();
        var target=read(input.target());
        var baselines = new LinkedHashMap<RevisionContext.Version, List<Passage>>();
        for (var base : input.bases()) baselines.put(base, read(base));
        long extracted = System.nanoTime();
        var aligned=new LinkedHashMap<Integer,List<Change>>();
        var diff=new ArrayList<Pair>();
        for (var entry : baselines.entrySet()) {
            var base = entry.getKey();
            var changes=align(entry.getValue(),target);
            aligned.put(base.number(),changes);
            diff.add(new Pair(base.number(),input.target().number(),
                    changes.stream().filter(c->!"UNCHANGED".equals(c.type())).toList(),base.pdf(),input.target().pdf()));
        }
        jobs.comparisonTiming(claim, millis(extracted - start), millis(System.nanoTime() - extracted));
        jobs.checkpoint(claim,"SPLITTING",diff,null,null,false);
        var assessment=new RevisionAssessment(json,(prompt,payload)->call(claim,prompt,payload),jobs.privateValues(input));
        var requirements=claim.requirements()==null ? assessment.split(input) : claim.requirements();
        var items=new ArrayList<>(claim.items());
        jobs.checkpoint(claim,"ASSESSING",null,requirements,null,false);
        for (int i=items.size();i<requirements.size();i+=3) {
            var batch=new ArrayList<RevisionAssessment.Evidence>();
            var evaluated = new HashMap<String, RevisionAssessment.Item>();
            var rows = requirements.subList(i, Math.min(i + 3, requirements.size()));
            long retrieveStarted = System.nanoTime();
            for (var requirement : rows) {
                var comparison = aligned.get(requirement.baseVersion());
                var literal = RevisionAssessment.checkLiteralDeletion(requirement, comparison, target);
                if (literal.isPresent()) {
                    evaluated.put(requirement.id(), literal.get());
                } else {
                    var query = requirement.text() + " " + requirement.origins().get(0).quote();
                    batch.add(new RevisionAssessment.Evidence(requirement, retrieve(query, comparison, 8)));
                }
            }
            jobs.retrievalTiming(claim, millis(System.nanoTime() - retrieveStarted));
            for (var item : assessment.assess(batch)) evaluated.put(item.requirement().id(), item);
            for (var requirement : rows) items.add(evaluated.get(requirement.id()));
            jobs.checkpoint(claim,"ASSESSING",null,null,items,false);
        }
        jobs.checkpoint(claim,"COMPLETED",null,null,items,true);
    }

    private String call(RevisionJobs.Claim claim,String instructions,String payload) throws IOException {
        jobs.active(claim);
        AihubmixChat.Response response=null;
        long start=System.nanoTime();
        try {
            response=client.call(claim.model(),instructions,payload,4096);
            if (response.outputFailure()!=null) throw new AihubmixChat.Failure(response.outputFailure());
            return response.content();
        } finally { jobs.usage(claim,response,millis(System.nanoTime() - start)); }
    }

    private static long millis(long nanos) { return nanos / 1_000_000; }

    private List<Passage> read(RevisionContext.Version version) throws IOException {
        var dir=Files.createTempDirectory("paperly-revision-");
        var word=dir.resolve("report.docx");
        try {
            files.copyVerified(version.word(),word);
            return passages(version.number(),extractor.readForRevision(word),version.topic());
        } finally {
            Files.deleteIfExists(word);
            Files.deleteIfExists(dir);
        }
    }
}
