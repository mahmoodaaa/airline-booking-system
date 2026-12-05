package com.project.notificationservice.consumer;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;

/** Pure contract validation. Database failures never enter the invalid-record path. */
@Component
public class NotificationEventValidator {

    private static final Set<String> ENVELOPE_FIELDS = Set.of("eventId", "eventType", "schemaVersion",
            "producer", "aggregateType", "aggregateId", "occurredAt", "payload");
    private final ObjectReader reader;
    private final ObjectMapper mapper;

    public NotificationEventValidator(ObjectMapper mapper) {
        this.mapper = mapper;
        this.reader = mapper.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public ValidatedEvent validate(ConsumerRecord<byte[], byte[]> record) {
        JsonNode root;
        String json = utf8(record.value(), "NULL_VALUE");
        try {
            root = reader.readTree(json);
        } catch (JacksonException ex) {
            throw invalid("INVALID_JSON");
        }
        UUID extractedId = tryEventId(root);
        try {
            requireFields(root, ENVELOPE_FIELDS);
            UUID eventId = uuid(root, "eventId");
            String type = text(root, "eventType");
            JsonNode version = root.get("schemaVersion");
            if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() != 1) {
                throw invalid("UNSUPPORTED_SCHEMA_VERSION");
            }
            boolean booking = switch (type) {
                case "BookingConfirmed", "BookingExpired", "BookingCancelled" -> true;
                case "PaymentSucceeded", "PaymentRefunded" -> false;
                default -> throw invalid("UNSUPPORTED_EVENT_TYPE");
            };
            String producer = text(root, "producer");
            String aggregateType = text(root, "aggregateType");
            if (!record.topic().equals(booking ? "booking.events.v1" : "payment.events.v1")
                    || !producer.equals(booking ? "booking-service" : "payment-service")
                    || !aggregateType.equals(booking ? "BOOKING" : "PAYMENT")) {
                throw invalid("EVENT_SOURCE_MISMATCH");
            }
            UUID aggregateId = uuid(root, "aggregateId");
            String key = utf8(record.key(), "NULL_KEY");
            if (!parseUuid(key).equals(aggregateId)) throw invalid("KEY_IDENTITY_MISMATCH");
            Instant occurredAt = instant(root, "occurredAt");
            JsonNode payload = root.get("payload");
            Set<String> payloadFields = switch (type) {
                case "BookingConfirmed" -> Set.of("bookingId", "userId", "paymentId", "confirmedAt");
                case "BookingExpired" -> Set.of("bookingId", "userId", "expiresAt");
                case "BookingCancelled" -> Set.of("bookingId", "userId");
                case "PaymentSucceeded" -> Set.of("paymentId", "bookingId", "userId", "amount", "currency", "succeededAt");
                case "PaymentRefunded" -> Set.of("paymentId", "bookingId", "userId", "providerRefundId", "refundedAt");
                default -> throw invalid("UNSUPPORTED_EVENT_TYPE");
            };
            requireFields(payload, payloadFields);
            UUID userId = uuid(payload, "userId");
            if (!uuid(payload, booking ? "bookingId" : "paymentId").equals(aggregateId)) {
                throw invalid("PAYLOAD_IDENTITY_MISMATCH");
            }
            ObjectNode semanticPayload = (ObjectNode) payload.deepCopy();
            for (String field : payloadFields) {
                if (field.endsWith("Id") && !field.equals("providerRefundId")) {
                    semanticPayload.put(field, uuid(payload, field).toString());
                }
            }
            String occurrenceField = switch (type) {
                case "BookingConfirmed" -> "confirmedAt";
                case "PaymentSucceeded" -> "succeededAt";
                case "PaymentRefunded" -> "refundedAt";
                default -> null;
            };
            if (occurrenceField != null) {
                Instant payloadTime = instant(payload, occurrenceField);
                if (!payloadTime.equals(occurredAt)) throw invalid("EVENT_TIME_MISMATCH");
                semanticPayload.put(occurrenceField, payloadTime.toString());
            }
            if (type.equals("BookingExpired")) {
                semanticPayload.put("expiresAt", instant(payload, "expiresAt").toString());
            }
            if (type.equals("PaymentSucceeded")) {
                String amount = text(payload, "amount");
                if (amount.length() > 100 || !amount.matches("[0-9]+(?:\\.[0-9]+)?")) {
                    throw invalid("INVALID_AMOUNT");
                }
                semanticPayload.put("amount", new BigDecimal(amount).stripTrailingZeros().toPlainString());
                if (!text(payload, "currency").matches("[A-Z]{3}")) throw invalid("INVALID_CURRENCY");
            }
            if (type.equals("PaymentRefunded")) text(payload, "providerRefundId");
            ObjectNode semantic = mapper.createObjectNode();
            semantic.put("eventId", eventId.toString());
            semantic.put("eventType", type);
            semantic.put("schemaVersion", 1);
            semantic.put("producer", producer);
            semantic.put("aggregateType", aggregateType);
            semantic.put("aggregateId", aggregateId.toString());
            semantic.put("occurredAt", occurredAt.toString());
            semantic.set("payload", semanticPayload);
            return new ValidatedEvent(eventId, type, producer, aggregateType, aggregateId, occurredAt,
                    userId, mapper.writeValueAsString(payload), mapper.writeValueAsString(semantic));
        } catch (InvalidRecord ex) {
            throw new InvalidRecord(ex.reason(), extractedId);
        }
    }

    private static void requireFields(JsonNode node, Set<String> fields) {
        if (node == null || !node.isObject() || !Set.copyOf(node.propertyNames()).equals(fields)) {
            throw invalid("INVALID_CONTRACT_FIELDS");
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isString() || value.asString().isBlank()) throw invalid("INVALID_FIELD_TYPE");
        String text = value.asString();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == 0 || Character.isLowSurrogate(c)) throw invalid("INVALID_FIELD_ENCODING");
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(++i))) {
                    throw invalid("INVALID_FIELD_ENCODING");
                }
            }
        }
        return text;
    }

    private static UUID uuid(JsonNode node, String field) {
        return parseUuid(text(node, field));
    }

    private static UUID parseUuid(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (value.length() != 36 || !id.toString().equalsIgnoreCase(value)) throw invalid("INVALID_UUID");
            return id;
        } catch (IllegalArgumentException ex) {
            throw invalid("INVALID_UUID");
        }
    }

    private static Instant instant(JsonNode node, String field) {
        try {
            OffsetDateTime value = OffsetDateTime.parse(text(node, field));
            if (!value.getOffset().equals(ZoneOffset.UTC)) throw invalid("TIMESTAMP_NOT_UTC");
            if (value.getYear() < 1 || value.getYear() > 9999) throw invalid("TIMESTAMP_OUT_OF_RANGE");
            return value.toInstant();
        } catch (DateTimeParseException ex) {
            throw invalid("INVALID_TIMESTAMP");
        }
    }

    private static String utf8(byte[] bytes, String nullReason) {
        if (bytes == null) throw invalid(nullReason);
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException ex) {
            throw invalid("INVALID_UTF8");
        }
    }

    private static UUID tryEventId(JsonNode node) {
        try {
            return node != null && node.isObject() ? uuid(node, "eventId") : null;
        } catch (InvalidRecord ignored) {
            return null;
        }
    }

    private static InvalidRecord invalid(String reason) { return new InvalidRecord(reason, null); }

    public record ValidatedEvent(UUID eventId, String eventType, String producer, String aggregateType,
                                 UUID aggregateId, Instant occurredAt, UUID userId,
                                 String payloadJson, String semanticEnvelope) {}

    public static final class InvalidRecord extends RuntimeException {
        private final String reason;
        private final UUID eventId;

        public InvalidRecord(String reason, UUID eventId) {
            super(reason); // Never retain parser exceptions or untrusted input in error logs.
            this.reason = reason;
            this.eventId = eventId;
        }

        public String reason() { return reason; }
        public UUID eventId() { return eventId; }
    }
}
