package com.project.notificationservice.service.impl;

import com.project.notificationservice.config.NotificationProperties;
import com.project.notificationservice.consumer.NotificationEventValidator.ValidatedEvent;
import com.project.notificationservice.service.NotificationIngestionService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.context.annotation.DependsOn;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.ZoneOffset;
import java.util.UUID;

/** Short local transactions only. No Kafka, HTTP or SMTP calls. */
@Service
@DependsOn("notificationDestinationSafety")
public class NotificationIngestionServiceImpl implements NotificationIngestionService {

    private final JdbcTemplate jdbc;
    private final String destinationId;

    public NotificationIngestionServiceImpl(JdbcTemplate jdbc, NotificationProperties properties) {
        this.jdbc = jdbc;
        this.destinationId = properties.delivery().destinationId();
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, timeout = 5)
    public void ingest(ConsumerRecord<byte[], byte[]> record, ValidatedEvent event) {
        int inserted = jdbc.update("""
                INSERT INTO consumed_events(event_id, event_type, schema_version, producer, aggregate_type,
                    aggregate_id, occurred_at, payload, topic, partition_id, offset_value, semantic_envelope)
                VALUES (?, ?, 1, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?::jsonb)
                ON CONFLICT (event_id) DO NOTHING
                """, event.eventId(), event.eventType(), event.producer(), event.aggregateType(), event.aggregateId(),
                event.occurredAt().atOffset(ZoneOffset.UTC), event.payloadJson(), record.topic(), record.partition(),
                record.offset(), event.semanticEnvelope());
        if (inserted == 0) {
            // ON CONFLICT waits for a competing writer. This NEW statement sees its committed row.
            String rejection = jdbc.queryForObject("""
                    SELECT CASE WHEN semantic_envelope IS NULL THEN 'LEGACY_INBOX_UNVERIFIABLE'
                        WHEN semantic_envelope = ?::jsonb THEN NULL ELSE 'EVENT_ID_CONFLICT' END
                    FROM consumed_events WHERE event_id=?
                    """, String.class, event.semanticEnvelope(), event.eventId());
            if (rejection != null) appendRejection(record, rejection, event.eventId());
            return;
        }
        UUID notificationId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO email_notifications(notification_id, event_id, user_id, template_code,
                    destination_id, message_id)
                VALUES (?, ?, ?, ?, ?, ?)
                """, notificationId, event.eventId(), event.userId(), event.eventType(), destinationId,
                "<" + notificationId + "@notifications.airline.invalid>");
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, timeout = 5)
    public void quarantine(ConsumerRecord<byte[], byte[]> record, String reason, UUID eventId) {
        appendRejection(record, reason, eventId);
    }

    private void appendRejection(ConsumerRecord<byte[], byte[]> record, String reason, UUID eventId) {
        int inserted = jdbc.update("""
                INSERT INTO rejected_messages(topic, partition_id, offset_value, raw_key, raw_value,
                    reason_code, extracted_event_id) VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (topic, partition_id, offset_value) DO NOTHING
                """, record.topic(), record.partition(), record.offset(), record.key(), record.value(), reason, eventId);
        if (inserted == 0) {
            Boolean same = jdbc.queryForObject("""
                    SELECT raw_key IS NOT DISTINCT FROM ?::bytea AND raw_value IS NOT DISTINCT FROM ?::bytea
                    FROM rejected_messages WHERE topic=? AND partition_id=? AND offset_value=?
                    """, Boolean.class, record.key(), record.value(), record.topic(), record.partition(), record.offset());
            if (!Boolean.TRUE.equals(same)) throw new IllegalStateException("QUARANTINE_COORDINATE_CONFLICT");
        }
    }
}
