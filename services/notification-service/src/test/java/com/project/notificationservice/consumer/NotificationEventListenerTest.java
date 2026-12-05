package com.project.notificationservice.consumer;

import com.project.notificationservice.service.NotificationIngestionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.TransactionSystemException;
import tools.jackson.databind.json.JsonMapper;

import java.sql.SQLException;

import static com.project.notificationservice.EventFixtures.*;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class NotificationEventListenerTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final NotificationIngestionService ingestion = mock(NotificationIngestionService.class);
    private final NotificationEventListener listener = new NotificationEventListener(new NotificationEventValidator(mapper), ingestion);
    private final Acknowledgment ack = mock(Acknowledgment.class);

    @Test
    void acknowledgesOnlyAfterTransactionalServiceReturns() {
        var record = record(mapper, event(mapper, "BookingCancelled"), 0);
        listener.onMessage(record, ack);
        var order = inOrder(ingestion, ack);
        order.verify(ingestion).ingest(eq(record), any());
        order.verify(ack).acknowledge();
    }

    @Test
    void databaseFailureIsNeverQuarantinedOrAcknowledged() {
        var record = record(mapper, event(mapper, "BookingCancelled"), 0);
        doThrow(new DataAccessResourceFailureException("Untrusted SQL row contents")).when(ingestion).ingest(any(), any());
        assertThatThrownBy(() -> listener.onMessage(record, ack)).hasMessage("NOTIFICATION_DATABASE_FAILURE")
                .hasNoCause();
        verify(ingestion, never()).quarantine(any(), any(), any());
        verifyNoInteractions(ack);
    }

    @Test
    void invalidRecordNeedsCommittedQuarantineBeforeAcknowledgement() {
        var record = new org.apache.kafka.clients.consumer.ConsumerRecord<byte[], byte[]>("booking.events.v1", 0, 0, null, bytes("{"));
        listener.onMessage(record, ack);
        var order = inOrder(ingestion, ack);
        order.verify(ingestion).quarantine(record, "INVALID_JSON", null);
        order.verify(ack).acknowledge();
        verify(ingestion, never()).ingest(any(), any());
    }

    @Test
    void quarantineFailureCannotAcknowledge() {
        var record = new org.apache.kafka.clients.consumer.ConsumerRecord<byte[], byte[]>("booking.events.v1", 0, 0, null, null);
        doThrow(new DataAccessResourceFailureException("DB offline")).when(ingestion).quarantine(any(), any(), any());
        assertThatThrownBy(() -> listener.onMessage(record, ack)).hasMessage("NOTIFICATION_DATABASE_FAILURE");
        verifyNoInteractions(ack);
    }

    @Test
    void rejectsAmbientDatabaseTransactionsBeforeAnyProcessing() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> listener.onMessage(record(mapper, event(mapper, "BookingCancelled"), 0), ack))
                    .hasMessageContaining("outside a database transaction");
            verifyNoInteractions(ingestion, ack);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void databaseDiagnosticsExposeOnlySafeCodesAndCoordinates(CapturedOutput output) {
        var record = record(mapper, event(mapper, "BookingCancelled"), 42);
        var databaseError = new SQLException("PRIVATE_SQL_PARAMETER_PAYLOAD", "23514");
        doThrow(new DataIntegrityViolationException("PRIVATE_SQL_STATEMENT", databaseError))
                .when(ingestion).ingest(any(), any());
        assertThatThrownBy(() -> listener.onMessage(record, ack)).hasMessage("NOTIFICATION_DATABASE_FAILURE").hasNoCause();
        assertThat(output.getAll()).contains("operation=INGEST", "topic=booking.events.v1", "partition=0",
                "offset=42", "exceptionType=DataIntegrityViolationException", "sqlState=23514")
                .doesNotContain("PRIVATE_SQL_PARAMETER_PAYLOAD", "PRIVATE_SQL_STATEMENT");
        verifyNoInteractions(ack);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void commitFailureDiagnosticsDoNotPrintTheOriginalCause(CapturedOutput output) {
        var record = record(mapper, event(mapper, "BookingCancelled"), 43);
        doThrow(new TransactionSystemException("PRIVATE_COMMIT_MESSAGE",
                new SQLException("PRIVATE_COMMIT_PAYLOAD", "08006"))).when(ingestion).ingest(any(), any());
        assertThatThrownBy(() -> listener.onMessage(record, ack)).hasNoCause();
        assertThat(output.getAll()).contains("exceptionType=TransactionSystemException", "sqlState=08006")
                .doesNotContain("PRIVATE_COMMIT_MESSAGE", "PRIVATE_COMMIT_PAYLOAD");
        verifyNoInteractions(ack);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void unexpectedSqlStateTextIsNotLogged(CapturedOutput output) {
        var record = record(mapper, event(mapper, "BookingCancelled"), 44);
        doThrow(new DataAccessResourceFailureException("PRIVATE_DB_MESSAGE",
                new SQLException("PRIVATE_DB_PAYLOAD", "unsafe\nPRIVATE_STATE"))).when(ingestion).ingest(any(), any());
        assertThatThrownBy(() -> listener.onMessage(record, ack)).hasNoCause();
        assertThat(output.getAll()).contains("sqlState=UNKNOWN").doesNotContain("PRIVATE_STATE", "PRIVATE_DB_MESSAGE", "PRIVATE_DB_PAYLOAD");
        verifyNoInteractions(ack);
    }
}
