package com.project.notificationservice.service.impl;

import com.project.notificationservice.service.NotificationTemplateService;
import com.project.notificationservice.template.RenderedEmail;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.UUID;

@Service
public class NotificationTemplateServiceImpl implements NotificationTemplateService {
    private final ObjectReader reader;

    public NotificationTemplateServiceImpl(ObjectMapper mapper) {
        this.reader = mapper.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @Override
    public RenderedEmail render(String eventType, Instant occurredAt, String payloadJson) {
        Objects.requireNonNull(eventType, "eventType is required");
        Objects.requireNonNull(occurredAt, "occurredAt is required");
        final JsonNode payload;
        try {
            payload = reader.readTree(payloadJson);
        } catch (JacksonException | IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid email template payload");
        }
        if (payload == null || !payload.isObject()) throw new IllegalArgumentException("Invalid email template payload");
        String bookingId = id(payload, "bookingId");
        String subject;
        String body;
        switch (eventType) {
            case "BookingConfirmed" -> {
                subject = "Booking confirmed";
                body = "Booking " + bookingId + " was confirmed at " + time(payload, "confirmedAt")
                        + ".\nPayment reference: " + id(payload, "paymentId") + ".";
            }
            case "BookingExpired" -> {
                subject = "Booking expired";
                body = "Booking " + bookingId + " expired.\nBooking payment deadline: " + time(payload, "expiresAt")
                        + ".\nExpiration event recorded at: " + occurredAt + "."
                        + "\nThis booking event does not determine the payment or refund status.";
            }
            case "BookingCancelled" -> {
                subject = "Booking cancelled";
                body = "Cancellation of booking " + bookingId + " was recorded at " + occurredAt
                        + ".\nThis notification does not imply that a refund was issued.";
            }
            case "PaymentSucceeded" -> {
                subject = "Payment received — booking confirmation is separate";
                body = "Payment " + id(payload, "paymentId") + " for booking " + bookingId
                        + " succeeded at " + time(payload, "succeededAt") + ".\nAmount: "
                        + text(payload, "amount") + " " + text(payload, "currency")
                        + ".\nPayment success alone does not guarantee booking confirmation."
                        + " Booking confirmation is reported separately through BookingConfirmed.";
            }
            case "PaymentRefunded" -> {
                subject = "Technical refund confirmed";
                body = "A technical refund for payment " + id(payload, "paymentId") + ", related to booking "
                        + bookingId + ", was confirmed successful at " + time(payload, "refundedAt")
                        + ".\nRefund reference: " + text(payload, "providerRefundId") + ".";
            }
            default -> throw new IllegalArgumentException("Unsupported email template event type");
        }
        body += "\nEvent time: " + occurredAt + ". This message describes that event; later events may exist.";
        String html = "<html><body><p>" + HtmlUtils.htmlEscape(body).replace("\n", "<br>") + "</p></body></html>";
        return new RenderedEmail(eventType, 1, subject, body, html);
    }

    private static String text(JsonNode payload, String field) {
        var value = payload.get(field);
        if (value == null || !value.isString() || value.asString().isBlank()) {
            throw new IllegalArgumentException("Missing or invalid email template field");
        }
        return value.asString();
    }

    private static String id(JsonNode payload, String field) {
        try {
            return UUID.fromString(text(payload, field)).toString();
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid email template identity");
        }
    }

    private static Instant time(JsonNode payload, String field) {
        try {
            return Instant.parse(text(payload, field));
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Invalid email template timestamp");
        }
    }
}
