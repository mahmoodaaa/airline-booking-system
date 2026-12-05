package com.project.notificationservice.delivery;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "notification.delivery.enabled", havingValue = "true")
public class NotificationDeliveryJob {
    private final NotificationDeliveryWorker worker;

    public NotificationDeliveryJob(NotificationDeliveryWorker worker) { this.worker = worker; }

    @Scheduled(fixedDelayString = "${notification.delivery.poll-delay:1s}",
            initialDelayString = "${notification.delivery.poll-delay:1s}", scheduler = "notificationDeliveryScheduler")
    public void deliver() { worker.runOnce(); }
}
