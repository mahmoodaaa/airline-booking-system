package com.project.notificationservice.delivery.model;

/** Persisted once, reused verbatim on safe retries. Never include content in diagnostics. */
public record PreparedEmail(String recipient, String subject, String text, String html) {
    @Override public String toString() { return "PreparedEmail[redacted]"; }
}
