package com.project.notificationservice.consumer;

import com.project.notificationservice.consumer.NotificationEventValidator.InvalidRecord;
import com.project.notificationservice.consumer.NotificationEventValidator.ValidatedEvent;
import com.project.notificationservice.service.NotificationIngestionService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "notification.consumer.enabled", havingValue = "true")
public class NotificationEventListener {

    private static final Logger log = LoggerFactory.getLogger(NotificationEventListener.class);

    private final NotificationEventValidator validator;
    private final NotificationIngestionService ingestion;

    public NotificationEventListener(NotificationEventValidator validator, NotificationIngestionService ingestion) {
        this.validator = validator;
        this.ingestion = ingestion;
    }

    @KafkaListener(id = "notification-events", idIsGroup = false,
            groupId = "${notification.consumer.group-id:notification-service-local-v1}",
            topics = {"booking.events.v1", "payment.events.v1"},
            containerFactory = "notificationKafkaListenerContainerFactory")
    public void onMessage(ConsumerRecord<byte[], byte[]> record, Acknowledgment acknowledgment) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Notification listener must run outside a database transaction");
        }
        ValidatedEvent event = null;
        InvalidRecord rejection = null;
        try {
            event = validator.validate(record);
        } catch (InvalidRecord ex) {
            rejection = ex;
        }
        try {
            if (rejection == null) ingestion.ingest(record, event);
            else ingestion.quarantine(record, rejection.reason(), rejection.eventId());
        } catch (DataAccessException | TransactionException ex) {
            UUID eventId = event != null ? event.eventId() : rejection.eventId();
            logDatabaseFailure(record, eventId, rejection == null ? "INGEST" : "QUARANTINE", ex);
            // Never attach PostgreSQL messages/causes: they may contain failing row contents.
            throw new IllegalStateException("NOTIFICATION_DATABASE_FAILURE");
        }
        // The separate Spring transactional proxy has completed COMMIT before returning.
        acknowledgment.acknowledge();
    }

    private static void logDatabaseFailure(ConsumerRecord<byte[], byte[]> record, UUID eventId,
                                          String operation, RuntimeException exception) {
        String sqlState = "UNKNOWN";
        Throwable cause = exception;
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().matches("[A-Z0-9]{5}")) {
                sqlState = sql.getSQLState();
                break;
            }
        }
        String topic = switch (record.topic()) {
            case "booking.events.v1", "payment.events.v1" -> record.topic();
            default -> "UNSUPPORTED_TOPIC";
        };
        log.warn("Notification database failure operation={} topic={} partition={} offset={} eventId={} exceptionType={} sqlState={}",
                operation, topic, record.partition(), record.offset(), eventId,
                exception.getClass().getSimpleName(), sqlState);
    }
}
