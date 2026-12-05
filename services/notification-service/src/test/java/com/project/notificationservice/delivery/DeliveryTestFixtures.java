package com.project.notificationservice.delivery;

import com.project.notificationservice.config.NotificationProperties;
import com.project.notificationservice.config.NotificationSmtpProperties;
import java.time.Duration;
import java.util.Set;

public final class DeliveryTestFixtures {
    private DeliveryTestFixtures() {}
    public static NotificationDeliveryPolicy localPolicy() {
        return new NotificationDeliveryPolicy(new NotificationProperties(
                new NotificationProperties.Consumer(false,"unit",Duration.ofSeconds(1)),
                new NotificationProperties.Delivery(false,"LOCAL_MAILPIT","local-mailpit")),
                new NotificationSmtpProperties(false,"airline@notifications.airline.invalid",false,Set.of(),null));
    }
}
