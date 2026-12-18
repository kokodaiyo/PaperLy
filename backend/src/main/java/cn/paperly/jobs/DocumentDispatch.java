package cn.paperly.jobs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "paperly.worker.enabled", havingValue = "true")
class DocumentDispatch {
    static final String QUEUE = "paperly.document.jobs";
    private static final String EXCHANGE = "paperly.document";
    private static final Logger log = LoggerFactory.getLogger(DocumentDispatch.class);

    private record Pending(DocumentOutbox.Dispatch dispatch, CorrelationData confirmation) {}

    private final DocumentOutbox outbox;
    private final RabbitTemplate rabbit;

    DocumentDispatch(DocumentOutbox outbox, RabbitTemplate rabbit) {
        this.outbox = outbox;
        this.rabbit = rabbit;
    }

    @Bean
    ThreadPoolTaskScheduler taskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(3);
        scheduler.setThreadNamePrefix("document-scheduler-");
        return scheduler;
    }

    @Bean
    Queue documentJobQueue() {
        // Database attempts bound conversion retries. A database outage must not exhaust
        // the broker's redelivery limit before the consumer can claim a job.
        return QueueBuilder.durable(QUEUE).quorum().withArgument("x-delivery-limit", -1).build();
    }

    @Bean
    DirectExchange documentJobExchange() {
        return new DirectExchange(EXCHANGE);
    }

    @Bean
    Binding documentJobBinding(Queue documentJobQueue, DirectExchange documentJobExchange) {
        return BindingBuilder.bind(documentJobQueue).to(documentJobExchange).with(QUEUE);
    }

    @Scheduled(fixedDelayString = "${paperly.worker.dispatch-ms:1000}")
    void publish() {
        List<DocumentOutbox.Dispatch> reserved = outbox.reserve();
        List<Pending> sent = new ArrayList<>(reserved.size());
        for (var dispatch : reserved) {
            var confirmation = new CorrelationData(dispatch.token() + ":" + dispatch.jobId());
            try {
                rabbit.convertAndSend(EXCHANGE, QUEUE, dispatch.jobId().toString(), confirmation);
                confirmation.getFuture().orTimeout(5, TimeUnit.SECONDS);
                sent.add(new Pending(dispatch, confirmation));
            } catch (RuntimeException error) {
                log.warn("Document dispatch could not connect to RabbitMQ: {}", error.getMessage());
                reserved.subList(sent.size(), reserved.size()).forEach(outbox::retry);
                break;
            }
        }
        for (Pending pending : sent) {
            if (confirmed(pending.confirmation())) {
                outbox.published(pending.dispatch());
            } else {
                log.warn("Document dispatch was not confirmed job={}", pending.dispatch().jobId());
                outbox.retry(pending.dispatch());
            }
        }
    }

    private boolean confirmed(CorrelationData confirmation) {
        try {
            return confirmation.getFuture().join().isAck() && confirmation.getReturned() == null;
        } catch (CompletionException error) {
            return false;
        }
    }
}
