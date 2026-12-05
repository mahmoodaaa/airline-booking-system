package com.project.notificationservice.delivery.model;

import java.time.Instant;
import java.util.UUID;

public record DeliveryClaim(UUID notificationId, UUID lockToken, UUID userId, String templateCode,
        int templateVersion, String payload, Instant occurredAt, String messageId, int attempt,
        PreparedEmail snapshot, String destinationId, Instant originalOccurredAt) {
    @Override public String toString() {
        return "DeliveryClaim[notificationId=" + notificationId + ", attempt=" + attempt + "]";
    }
}
