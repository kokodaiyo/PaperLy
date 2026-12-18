package cn.paperly.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

@Configuration
@EnableScheduling
@ConditionalOnWebApplication
public class NotificationDelivery {
    private static final Logger log = LoggerFactory.getLogger(NotificationDelivery.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public NotificationDelivery(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Scheduled(fixedDelayString = "${paperly.notifications.poll-ms:1000}")
    public void deliverPending() {
        try {
            var keys = jdbc.queryForList("""
                    SELECT event_key FROM notification_outbox
                    WHERE delivered_at IS NULL AND failed_at IS NULL AND next_attempt_at <= clock_timestamp()
                    ORDER BY next_attempt_at LIMIT 50
                    """, String.class);
            keys.forEach(this::deliver);
        } catch (RuntimeException error) {
            log.error("Could not poll notifications", error);
        }
    }

    private void deliver(String key) {
        try {
            transactions.executeWithoutResult(status -> {
                var claim = jdbc.queryForList("""
                        SELECT event_key FROM notification_outbox
                        WHERE event_key = ? AND delivered_at IS NULL AND failed_at IS NULL
                          AND next_attempt_at <= clock_timestamp()
                        FOR UPDATE SKIP LOCKED
                        """, String.class, key);
                if (claim.isEmpty()) return;
                jdbc.update("""
                        INSERT INTO user_notification(id, event_key, recipient_id, kind, title, summary, target_id, occurred_at)
                        SELECT ?, event_key, recipient_id, kind, title, summary, target_id, occurred_at
                        FROM notification_outbox WHERE event_key = ? ON CONFLICT (event_key) DO NOTHING
                        """, UUID.randomUUID(), key);
                jdbc.update("UPDATE notification_outbox SET delivered_at = clock_timestamp() WHERE event_key = ?", key);
            });
        } catch (RuntimeException error) {
            log.error("Could not deliver notification event {}", key, error);
            jdbc.update("""
                    UPDATE notification_outbox SET attempts = attempts + 1, last_error = ?,
                        next_attempt_at = clock_timestamp() + (attempts + 1) * interval '30 seconds',
                        failed_at = CASE WHEN attempts >= 4 THEN clock_timestamp() END
                    WHERE event_key = ? AND delivered_at IS NULL AND failed_at IS NULL
                      AND next_attempt_at <= clock_timestamp()
                    """, error.getClass().getSimpleName(), key);
        }
    }
}
