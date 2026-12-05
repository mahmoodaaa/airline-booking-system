package com.project.notificationservice.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("notification.delivery")
public record NotificationDeliveryProperties(
        @DefaultValue("60s") Duration preparationLease,
        @DefaultValue("60s") Duration sendingLease,
        @DefaultValue("30s") Duration smtpDeadline,
        @DefaultValue("10s") Duration retryDelay,
        @DefaultValue("15m") Duration maxRetryDelay,
        @DefaultValue("5") int maxAttempts,
        @DefaultValue("1s") Duration pollDelay) {

    public long retryMillis(int attempt) {
        long multiplier = 1L << Math.min(20, Math.max(0, attempt - 1));
        return Math.min(maxRetryDelay.toMillis(), retryDelay.toMillis() * multiplier);
    }
}
