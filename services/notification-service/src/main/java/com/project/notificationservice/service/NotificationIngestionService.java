package com.project.notificationservice.service;

import com.project.notificationservice.consumer.NotificationEventValidator.ValidatedEvent;
import org.apache.kafka.clients.consumer.ConsumerRecord;

import java.util.UUID;

/**
 * Short, independent ingestion transactions. Successful return through the Spring
 * proxy means COMMIT completed; the caller may then acknowledge the Kafka offset.
 * No Kafka, HTTP or SMTP calls are allowed inside these transactions.
 */
public interface NotificationIngestionService {

    /** Atomically persists a validated event and its intent, or resolves its replay/conflict. */
    void ingest(ConsumerRecord<byte[], byte[]> record, ValidatedEvent event);

    /** Durably quarantines an invalid record, idempotently by topic/partition/offset. */
    void quarantine(ConsumerRecord<byte[], byte[]> record, String reason, UUID eventId);
}
