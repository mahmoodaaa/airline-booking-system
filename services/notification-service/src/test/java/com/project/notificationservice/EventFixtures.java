package com.project.notificationservice;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Test-only v1 contracts copied from the actual producer records/factories. */
public final class EventFixtures {
    public static final String TIME = "2026-11-28T12:13:14.123456Z";

    private EventFixtures() {}

    public static ObjectNode event(ObjectMapper mapper, String type) {
        boolean booking = type.startsWith("Booking");
        String bookingId = UUID.randomUUID().toString();
        String paymentId = UUID.randomUUID().toString();
        ObjectNode payload = mapper.createObjectNode();
        payload.put("bookingId", bookingId);
        payload.put("userId", UUID.randomUUID().toString());
        switch (type) {
            case "BookingConfirmed" -> {
                payload.put("paymentId", paymentId);
                payload.put("confirmedAt", TIME);
            }
            case "BookingExpired" -> payload.put("expiresAt", "2026-11-28T12:03:14.123456Z");
            case "BookingCancelled" -> { }
            case "PaymentSucceeded" -> {
                payload.put("paymentId", paymentId);
                payload.put("amount", "125.00");
                payload.put("currency", "USD");
                payload.put("succeededAt", TIME);
            }
            case "PaymentRefunded" -> {
                payload.put("paymentId", paymentId);
                payload.put("providerRefundId", "re_fixture_verified");
                payload.put("refundedAt", TIME);
            }
            default -> throw new IllegalArgumentException("Unknown fixture type");
        }
        ObjectNode envelope = mapper.createObjectNode();
        envelope.put("eventId", UUID.randomUUID().toString());
        envelope.put("eventType", type);
        envelope.put("schemaVersion", 1);
        envelope.put("producer", booking ? "booking-service" : "payment-service");
        envelope.put("aggregateType", booking ? "BOOKING" : "PAYMENT");
        envelope.put("aggregateId", booking ? bookingId : paymentId);
        envelope.put("occurredAt", TIME);
        envelope.set("payload", payload);
        return envelope;
    }

    public static ConsumerRecord<byte[], byte[]> record(ObjectMapper mapper, ObjectNode event, long offset) {
        String topic = event.path("producer").asString().equals("booking-service")
                ? "booking.events.v1" : "payment.events.v1";
        return new ConsumerRecord<>(topic, 0, offset, bytes(event.path("aggregateId").asString()),
                bytes(mapper.writeValueAsString(event)));
    }

    public static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
}
