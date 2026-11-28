package com.project.bookingservice.outbox;

import com.project.bookingservice.entity.Booking;
import com.project.bookingservice.enums.BookingStatus;
import com.project.bookingservice.outbox.event.PreparedBookingExpiredPayload;
import com.project.bookingservice.outbox.event.PreparedBookingCancelledPayload;
import com.project.bookingservice.outbox.writer.OutboxAppendRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@DisplayName("BookingOutboxEventFactory")
class BookingOutboxEventFactoryTest {

    private static final String PRODUCER = "booking-service";

    private ObjectMapper objectMapper;
    private BookingOutboxEventFactory factory;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        factory = new BookingOutboxEventFactory(objectMapper, PRODUCER);
    }

    @Test
    @DisplayName("bookingConfirmed builds v1 contract from the snapshot, without using a clock")
    void bookingConfirmed_buildsExpectedContract() {
        UUID bookingId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        UUID userId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
        UUID paymentId = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
        Instant confirmedAt = Instant.parse("2026-10-10T10:15:30.123Z");

        Booking booking = Booking.builder()
                .id(bookingId)
                .userId(userId)
                .paymentId(paymentId)
                .confirmedAt(LocalDateTime.ofInstant(confirmedAt, ZoneOffset.UTC))
                .status(BookingStatus.CONFIRMED)
                .flightId(UUID.randomUUID())
                .fareClassId(UUID.randomUUID())
                .passengerCount(1)
                .idempotencyKey("idem")
                .requestHash("a".repeat(64))
                .build();

        OutboxAppendRequest request = factory.bookingConfirmed(booking);
        JsonNode payload = objectMapper.readTree(request.payloadJson());

        assertThat(request.eventType()).isEqualTo("BookingConfirmed");
        assertThat(request.schemaVersion()).isEqualTo(1);
        assertThat(request.producer()).isEqualTo(PRODUCER);
        assertThat(request.aggregateType()).isEqualTo("BOOKING");
        assertThat(request.aggregateId()).isEqualTo(bookingId);
        assertThat(request.deduplicationKey()).isEqualTo("booking-confirmed:" + bookingId);
        assertThat(request.topic()).isEqualTo("booking.events.v1");
        assertThat(request.messageKey()).isEqualTo(bookingId.toString());
        assertThat(request.occurredAt()).isEqualTo(confirmedAt);

        assertThat(payload.get("bookingId").asText()).isEqualTo(bookingId.toString());
        assertThat(payload.get("userId").asText()).isEqualTo(userId.toString());
        assertThat(payload.get("paymentId").asText()).isEqualTo(paymentId.toString());
        assertThat(payload.get("confirmedAt").isTextual()).isTrue();
        assertThat(payload.get("confirmedAt").asText())
                .isEqualTo("2026-10-10T10:15:30.123Z")
                .endsWith("Z");
        assertThat(Instant.parse(payload.get("confirmedAt").asText())).isEqualTo(confirmedAt);
    }

    @Test
    @DisplayName("serialization failure becomes an unchecked IllegalStateException")
    void bookingConfirmed_serializationFailure_isUnchecked() {
        ObjectMapper throwingMapper = new ObjectMapper() {
            @Override
            public String writeValueAsString(Object value) throws JacksonException {
                throw new JacksonException("forced serialization failure") {};
            }
        };
        BookingOutboxEventFactory throwingFactory =
                new BookingOutboxEventFactory(throwingMapper, PRODUCER);

        Booking booking = Booking.builder()
                .id(UUID.randomUUID())
                .userId(UUID.randomUUID())
                .paymentId(UUID.randomUUID())
                .confirmedAt(LocalDateTime.now(ZoneOffset.UTC))
                .status(BookingStatus.CONFIRMED)
                .flightId(UUID.randomUUID())
                .fareClassId(UUID.randomUUID())
                .passengerCount(1)
                .idempotencyKey("idem")
                .requestHash("a".repeat(64))
                .build();

        assertThatThrownBy(() -> throwingFactory.bookingConfirmed(booking))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Failed to serialize booking outbox payload")
                .hasCauseInstanceOf(JacksonException.class);
    }

    @Test
    void bookingExpired_reusesPreparedJsonAndUsesFinalUpdatedAt() {
        ObjectMapper trackedMapper = spy(objectMapper);
        BookingOutboxEventFactory expiryFactory = new BookingOutboxEventFactory(trackedMapper, PRODUCER);
        Instant deadline = Instant.parse("2026-10-10T10:20:00.123456Z");
        Instant finalizedAt = Instant.parse("2026-10-10T10:20:07.654321Z");
        Booking booking = Booking.builder()
                .id(UUID.randomUUID())
                .userId(UUID.randomUUID())
                .expiresAt(LocalDateTime.ofInstant(deadline, ZoneOffset.UTC))
                .build();

        PreparedBookingExpiredPayload prepared = expiryFactory.prepareBookingExpired(booking);
        JsonNode payload = objectMapper.readTree(prepared.payloadJson());
        assertThat(payload.size()).isEqualTo(3);
        assertThat(payload.get("bookingId").asText()).isEqualTo(booking.getId().toString());
        assertThat(payload.get("userId").asText()).isEqualTo(booking.getUserId().toString());
        assertThat(Instant.parse(payload.get("expiresAt").asText())).isEqualTo(deadline);

        booking.setStatus(BookingStatus.EXPIRED);
        booking.setUpdatedAt(LocalDateTime.ofInstant(finalizedAt, ZoneOffset.UTC));
        OutboxAppendRequest request = expiryFactory.bookingExpired(booking, prepared);

        assertThat(request.eventType()).isEqualTo("BookingExpired");
        assertThat(request.schemaVersion()).isEqualTo(1);
        assertThat(request.producer()).isEqualTo(PRODUCER);
        assertThat(request.aggregateType()).isEqualTo("BOOKING");
        assertThat(request.aggregateId()).isEqualTo(booking.getId());
        assertThat(request.topic()).isEqualTo("booking.events.v1");
        assertThat(request.messageKey()).isEqualTo(booking.getId().toString());
        assertThat(request.deduplicationKey()).isEqualTo("booking-expired:" + booking.getId());
        assertThat(request.payloadJson()).isEqualTo(prepared.payloadJson());
        assertThat(request.occurredAt()).isEqualTo(finalizedAt).isNotEqualTo(deadline);
        verify(trackedMapper, times(1)).writeValueAsString(any());
    }

    @Test
    void bookingCancelled_reusesPreparedJsonAndUsesFinalUpdatedAt() {
        ObjectMapper trackedMapper = spy(objectMapper);
        BookingOutboxEventFactory cancellationFactory = new BookingOutboxEventFactory(trackedMapper, PRODUCER);
        Instant finalizedAt = Instant.parse("2026-10-10T10:20:07.654321Z");
        Booking booking = Booking.builder().id(UUID.randomUUID()).userId(UUID.randomUUID()).build();

        PreparedBookingCancelledPayload prepared = cancellationFactory.prepareBookingCancelled(booking);
        JsonNode payload = objectMapper.readTree(prepared.payloadJson());
        assertThat(payload.size()).isEqualTo(2);
        assertThat(payload.get("bookingId").asText()).isEqualTo(booking.getId().toString());
        assertThat(payload.get("userId").asText()).isEqualTo(booking.getUserId().toString());

        booking.setStatus(BookingStatus.CANCELLED);
        booking.setUpdatedAt(LocalDateTime.ofInstant(finalizedAt, ZoneOffset.UTC));
        OutboxAppendRequest request = cancellationFactory.bookingCancelled(booking, prepared);

        assertThat(request.eventType()).isEqualTo("BookingCancelled");
        assertThat(request.schemaVersion()).isEqualTo(1);
        assertThat(request.producer()).isEqualTo(PRODUCER);
        assertThat(request.aggregateType()).isEqualTo("BOOKING");
        assertThat(request.aggregateId()).isEqualTo(booking.getId());
        assertThat(request.topic()).isEqualTo("booking.events.v1");
        assertThat(request.messageKey()).isEqualTo(booking.getId().toString());
        assertThat(request.deduplicationKey()).isEqualTo("booking-cancelled:" + booking.getId());
        assertThat(request.payloadJson()).isEqualTo(prepared.payloadJson());
        assertThat(request.occurredAt()).isEqualTo(finalizedAt);
        verify(trackedMapper, times(1)).writeValueAsString(any());
    }

    @Test
    void prepareBookingCancelled_serializationFailure_isUnchecked() {
        ObjectMapper throwingMapper = new ObjectMapper() {
            @Override
            public String writeValueAsString(Object value) throws JacksonException {
                throw new JacksonException("forced cancellation serialization failure") {};
            }
        };
        BookingOutboxEventFactory throwingFactory = new BookingOutboxEventFactory(throwingMapper, PRODUCER);
        Booking booking = Booking.builder().id(UUID.randomUUID()).userId(UUID.randomUUID()).build();

        assertThatThrownBy(() -> throwingFactory.prepareBookingCancelled(booking))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Failed to serialize booking outbox payload")
                .hasCauseInstanceOf(JacksonException.class);
    }

    @Test
    void prepareBookingExpired_serializationFailure_isUnchecked() {
        ObjectMapper throwingMapper = new ObjectMapper() {
            @Override
            public String writeValueAsString(Object value) throws JacksonException {
                throw new JacksonException("forced expiry serialization failure") {};
            }
        };
        BookingOutboxEventFactory throwingFactory = new BookingOutboxEventFactory(throwingMapper, PRODUCER);
        Booking booking = Booking.builder()
                .id(UUID.randomUUID())
                .userId(UUID.randomUUID())
                .expiresAt(LocalDateTime.of(2026, 10, 10, 10, 20))
                .build();

        assertThatThrownBy(() -> throwingFactory.prepareBookingExpired(booking))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Failed to serialize booking outbox payload")
                .hasCauseInstanceOf(JacksonException.class);
    }
}
