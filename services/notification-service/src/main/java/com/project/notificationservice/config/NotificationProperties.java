package com.project.notificationservice.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("notification")
public record NotificationProperties(@DefaultValue Consumer consumer,
                                     @DefaultValue Delivery delivery) {

    public record Consumer(@DefaultValue("false") boolean enabled,
                           @DefaultValue("notification-service-local-v1") String groupId,
                           @DefaultValue("1s") Duration retryDelay) {}

    public record Delivery(@DefaultValue("false") boolean enabled,
                           @DefaultValue("LOCAL_MAILPIT") String mode,
                           @DefaultValue("local-mailpit") String destinationId) {}
}
