package com.project.notificationservice.service;

import com.project.notificationservice.service.impl.NotificationTemplateServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;

import static com.project.notificationservice.EventFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NotificationTemplateServiceTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final NotificationTemplateService templates = new NotificationTemplateServiceImpl(mapper);

    @ParameterizedTest
    @ValueSource(strings = {"BookingConfirmed", "BookingExpired", "BookingCancelled", "PaymentSucceeded", "PaymentRefunded"})
    void allFiveTemplatesUsePersistedFieldsAndAreDeterministic(String type) {
        var payload = event(mapper, type).path("payload");
        String original = mapper.writeValueAsString(payload);
        var first = templates.render(type, Instant.parse(TIME), original);
        var second = templates.render(type, Instant.parse(TIME), original);
        assertThat(first).isEqualTo(second);
        assertThat(first.templateCode()).isEqualTo(type);
        assertThat(first.version()).isEqualTo(1);
        assertThat(first.textBody()).contains(payload.path("bookingId").asString(), TIME);
        assertThat(first.subject()).isNotBlank().doesNotContain("\r", "\n");
        assertThat(first.htmlBody()).startsWith("<html>").contains("<br>");
        assertThat(mapper.writeValueAsString(payload)).isEqualTo(original);
    }

    @Test
    void successfulPaymentDoesNotClaimBookingConfirmation() {
        var payload = event(mapper, "PaymentSucceeded").path("payload");
        var email = templates.render("PaymentSucceeded", Instant.parse(TIME), mapper.writeValueAsString(payload));
        assertThat(email.subject()).contains("booking confirmation is separate");
        assertThat(email.textBody()).contains("125.00 USD", payload.path("paymentId").asString(),
                "Payment success alone does not guarantee booking confirmation", "BookingConfirmed");
    }

    @Test
    void refundNoticeDoesNotInventAmountCurrencyOrSettlementTime() {
        var payload = event(mapper, "PaymentRefunded").path("payload");
        var email = templates.render("PaymentRefunded", Instant.parse(TIME), mapper.writeValueAsString(payload));
        assertThat(email.textBody()).contains("technical refund", payload.path("paymentId").asString(), "re_fixture_verified")
                .doesNotContain("USD", "Amount:", "125.00", "business days", "card credited");
    }

    @Test
    void expirationSeparatesDeadlineFromEventTimeAndMakesNoFinancialFailureClaim() {
        var payload = event(mapper, "BookingExpired").path("payload");
        var email = templates.render("BookingExpired", Instant.parse(TIME), mapper.writeValueAsString(payload));
        assertThat(email.textBody()).contains(payload.path("expiresAt").asString(), TIME,
                "does not determine the payment or refund status").doesNotContain("payment failed", "no payment was taken");
    }

    @Test
    void cancellationUsesEnvelopeTimeWithoutRequiringCancelledAt() {
        var payload = event(mapper, "BookingCancelled").path("payload");
        assertThat(payload.has("cancelledAt")).isFalse();
        var occurredAt = Instant.parse("2026-11-29T00:01:02Z");
        var email = templates.render("BookingCancelled", occurredAt, mapper.writeValueAsString(payload));
        assertThat(email.textBody()).contains(occurredAt.toString(), "does not imply that a refund was issued");
    }

    @Test
    void htmlEscapesOpaqueProviderReferencesAndTextContent() {
        var payload = (ObjectNode) event(mapper, "PaymentRefunded").path("payload");
        payload.put("providerRefundId", "re_<img src=x onerror=alert(1)> & reference");
        var email = templates.render("PaymentRefunded", Instant.parse(TIME), mapper.writeValueAsString(payload));
        assertThat(email.textBody()).contains("<img src=x onerror=alert(1)>");
        assertThat(email.htmlBody()).contains("&lt;img", "&amp;").doesNotContain("<img", "<script");
    }

    @Test
    void missingOrUnsupportedDataFailsWithoutEchoingPayloads() {
        var payload = (ObjectNode) event(mapper, "BookingConfirmed").path("payload");
        payload.remove("paymentId");
        assertThatThrownBy(() -> templates.render("BookingConfirmed", Instant.parse(TIME), mapper.writeValueAsString(payload)))
                .isInstanceOf(IllegalArgumentException.class);
        var valid = event(mapper, "BookingCancelled").path("payload");
        assertThatThrownBy(() -> templates.render("UnsupportedEvent", Instant.parse(TIME), mapper.writeValueAsString(valid)))
                .hasMessage("Unsupported email template event type");
        assertThatThrownBy(() -> templates.render("BookingCancelled", Instant.parse(TIME), "PRIVATE_MALFORMED_JSON"))
                .hasMessage("Invalid email template payload").hasNoCause();
    }
}
