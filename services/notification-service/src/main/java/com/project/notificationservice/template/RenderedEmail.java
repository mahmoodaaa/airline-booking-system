package com.project.notificationservice.template;

/** Immutable content only; recipient and transport are deliberately separate. */
public record RenderedEmail(String templateCode, int version, String subject, String textBody, String htmlBody) {
    @Override
    public String toString() {
        return "RenderedEmail[templateCode=" + templateCode + ", version=" + version + "]";
    }
}
