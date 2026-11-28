package com.project.bookingservice.service.impl;

import com.project.bookingservice.enums.BookingStatus;
import com.project.bookingservice.outbox.BookingOutboxEventFactory;
import com.project.bookingservice.outbox.writer.OutboxWriter;
import com.project.bookingservice.repository.BookingRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BookingTransactionServiceImplTest {

    @Mock BookingRepository bookingRepository;
    @Mock BookingOutboxEventFactory bookingOutboxEventFactory;
    @Mock OutboxWriter outboxWriter;

    @InjectMocks BookingTransactionServiceImpl transactionService;

    @ParameterizedTest
    @CsvSource({"CONFIRMED, confirmPayment()", "EXPIRED, completeExpiry()", "CANCELLED, completeCancellation()"})
    void terminalEventTarget_isRejectedBeforeAnyDatabaseChange(BookingStatus newStatus, String dedicatedMethod) {
        assertThatThrownBy(() -> transactionService.transitionStatus(
                UUID.randomUUID(), BookingStatus.PAYMENT_PENDING, newStatus))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(dedicatedMethod);

        verifyNoInteractions(bookingRepository, bookingOutboxEventFactory, outboxWriter);
    }

    @Test
    void cancellationClaim_remainsAllowed() {
        UUID bookingId = UUID.randomUUID();
        BookingStatus expectedStatus = BookingStatus.PENDING;
        BookingStatus newStatus = BookingStatus.CANCELLING;
        when(bookingRepository.transitionStatus(
                eq(bookingId), eq(expectedStatus), eq(newStatus), any(LocalDateTime.class)))
                .thenReturn(1);

        assertThat(transactionService.transitionStatus(bookingId, expectedStatus, newStatus)).isTrue();

        verify(bookingRepository).transitionStatus(
                eq(bookingId), eq(expectedStatus), eq(newStatus), any(LocalDateTime.class));
        verifyNoInteractions(bookingOutboxEventFactory, outboxWriter);
    }
}
