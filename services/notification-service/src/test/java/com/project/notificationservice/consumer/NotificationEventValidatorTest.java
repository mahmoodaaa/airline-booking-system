package com.project.notificationservice.consumer;

import com.project.notificationservice.consumer.NotificationEventValidator.InvalidRecord;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.UUID;

import static com.project.notificationservice.EventFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NotificationEventValidatorTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final NotificationEventValidator validator = new NotificationEventValidator(mapper);

    @ParameterizedTest
    @ValueSource(strings = {"BookingConfirmed", "BookingExpired", "BookingCancelled", "PaymentSucceeded", "PaymentRefunded"})
    void validatesActualFiveContractsWithoutRegeneratingTheirData(String type) {
        ObjectNode original = event(mapper, type);
        var parsed = validator.validate(record(mapper, original, 10));
        assertThat(parsed.eventType()).isEqualTo(type);
        assertThat(parsed.eventId().toString()).isEqualTo(original.path("eventId").asString());
        assertThat(mapper.readTree(parsed.payloadJson())).isEqualTo(original.path("payload"));
        assertThat(parsed.userId().toString()).isEqualTo(original.path("payload").path("userId").asString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "schemaVersion|2|UNSUPPORTED_SCHEMA_VERSION",
            "schemaVersion|1.0|UNSUPPORTED_SCHEMA_VERSION",
            "schemaVersion|\"1\"|UNSUPPORTED_SCHEMA_VERSION",
            "eventType|\"UnknownEvent\"|UNSUPPORTED_EVENT_TYPE",
            "producer|\"other-service\"|EVENT_SOURCE_MISMATCH",
            "aggregateType|\"PAYMENT\"|EVENT_SOURCE_MISMATCH",
            "eventId|\"not-a-uuid\"|INVALID_UUID",
            "occurredAt|\"2026-11-28T12:13:14+03:00\"|TIMESTAMP_NOT_UTC",
            "occurredAt|\"invalid-time\"|INVALID_TIMESTAMP",
            "payload|\"encoded JSON\"|INVALID_CONTRACT_FIELDS",
            "payload|{}|INVALID_CONTRACT_FIELDS",
            "payload|null|INVALID_CONTRACT_FIELDS"
    })
    void rejectsMalformedOrUnsupportedContracts(String field, String value, String reason) {
        var root = event(mapper, "BookingCancelled");
        root.set(field, mapper.readTree(value));
        // Keep the source topic unchanged so producer changes test identity validation, not routing.
        var original = record(mapper, root, 1);
        var input = new ConsumerRecord<>("booking.events.v1", 0, 1, original.key(), original.value());
        assertThatThrownBy(() -> validator.validate(input)).isInstanceOf(InvalidRecord.class).hasMessage(reason);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "[]", "null", "", "{} {}", "{\"eventId\":1,\"eventId\":2}"})
    void rejectsInvalidJsonRootsAndDuplicateOrTrailingTokens(String body) {
        assertThatThrownBy(() -> validator.validate(new ConsumerRecord<>("booking.events.v1", 0, 1, bytes("key"), bytes(body))))
                .isInstanceOf(InvalidRecord.class);
    }

    @Test
    void invalidUtf8NullValuesAndNullKeysReachApplicationValidation() {
        var valid = record(mapper, event(mapper, "BookingCancelled"), 1);
        byte[] invalid = {(byte) 0xC3, 0x28};
        assertInvalid(new ConsumerRecord<>(valid.topic(), 0, 1, valid.key(), invalid), "INVALID_UTF8");
        assertInvalid(new ConsumerRecord<>(valid.topic(), 0, 1, invalid, valid.value()), "INVALID_UTF8");
        assertInvalid(new ConsumerRecord<>(valid.topic(), 0, 1, valid.key(), null), "NULL_VALUE");
        assertInvalid(new ConsumerRecord<>(valid.topic(), 0, 1, null, valid.value()), "NULL_KEY");
    }

    @Test
    void rejectsMismatchedKeyPayloadAndUnexpectedFields() {
        var root = event(mapper, "BookingCancelled");
        var valid = record(mapper, root, 1);
        assertInvalid(new ConsumerRecord<>(valid.topic(), 0, 1, bytes(UUID.randomUUID().toString()), valid.value()), "KEY_IDENTITY_MISMATCH");
        ((ObjectNode) root.path("payload")).put("bookingId", UUID.randomUUID().toString());
        assertInvalid(record(mapper, root, 1), "PAYLOAD_IDENTITY_MISMATCH");
        root = event(mapper, "BookingCancelled");
        root.put("extraEnvelopeField", "ignored data would break deduplication");
        assertInvalid(record(mapper, root, 1), "INVALID_CONTRACT_FIELDS");
        root.remove("extraEnvelopeField");
        ((ObjectNode) root.path("payload")).put("extraPayloadField", true);
        assertInvalid(record(mapper, root, 1), "INVALID_CONTRACT_FIELDS");
    }

    @Test
    void normalizesSemanticsButRetainsOriginalPayload() {
        var first = event(mapper, "PaymentSucceeded");
        var alternate = first.deepCopy();
        alternate.put("eventId", first.path("eventId").asString().toUpperCase());
        alternate.put("occurredAt", TIME.replace("Z", "+00:00"));
        ((ObjectNode) alternate.path("payload")).put("succeededAt", TIME.replace("Z", "+00:00"));
        ((ObjectNode) alternate.path("payload")).put("amount", "125.0000");
        var a = validator.validate(record(mapper, first, 1));
        var b = validator.validate(record(mapper, alternate, 2));
        assertThat(mapper.readTree(a.semanticEnvelope())).isEqualTo(mapper.readTree(b.semanticEnvelope()));
        assertThat(mapper.readTree(b.payloadJson()).path("amount").asString()).isEqualTo("125.0000");
    }

    @ParameterizedTest
    @ValueSource(strings = {"BookingConfirmed", "PaymentSucceeded", "PaymentRefunded"})
    void rejectsOccurrencePayloadTimestampMismatch(String type) {
        var root = event(mapper, type);
        root.put("occurredAt", "2026-11-28T12:13:15Z");
        assertInvalid(record(mapper, root, 1), "EVENT_TIME_MISMATCH");
    }

    @Test
    void rejectsPostgresIncompatiblePayloadStringsBeforePersistence() {
        var root = event(mapper, "PaymentRefunded");
        ((ObjectNode) root.path("payload")).put("providerRefundId", "re_\u0000invalid");
        assertInvalid(record(mapper, root, 1), "INVALID_FIELD_ENCODING");
        ((ObjectNode) root.path("payload")).put("providerRefundId", "re_PLACEHOLDER");
        var input = record(mapper, root, 1);
        // Inject the JSON escape as ASCII; UTF-8 encoding an unpaired Java surrogate repairs it first.
        String escaped = mapper.writeValueAsString(root).replace("re_PLACEHOLDER", "re_\\ud800");
        assertInvalid(new ConsumerRecord<>(input.topic(), 0, 1, input.key(), bytes(escaped)), "INVALID_FIELD_ENCODING");
    }

    private void assertInvalid(ConsumerRecord<byte[], byte[]> input, String reason) {
        assertThatThrownBy(() -> validator.validate(input)).isInstanceOf(InvalidRecord.class).hasMessage(reason);
    }
}
