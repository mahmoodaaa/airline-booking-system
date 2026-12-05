package com.project.notificationservice.service;

import com.project.notificationservice.template.RenderedEmail;

import java.time.Instant;

public interface NotificationTemplateService {
    /** Renders persisted event fields without clocks, enrichment, database writes or network calls. */
    RenderedEmail render(String eventType, Instant occurredAt, String payloadJson);
}
