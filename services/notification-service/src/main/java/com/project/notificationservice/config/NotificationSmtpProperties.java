package com.project.notificationservice.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.Set;

/** Credentials stay in Spring Mail; never include recipient/sender values in diagnostics. */
@ConfigurationProperties("notification.delivery")
public record NotificationSmtpProperties(@DefaultValue("false") boolean realEnabled,
        @DefaultValue("airline@notifications.airline.invalid") String sender,
        @DefaultValue("false") boolean senderVerified,
        Set<String> recipientAllowlist, String emailNotBefore) {
    public NotificationSmtpProperties {
        recipientAllowlist = recipientAllowlist == null ? Set.of() : Set.copyOf(recipientAllowlist);
    }
    @Override public String toString() { return "NotificationSmtpProperties[redacted]"; }
}
