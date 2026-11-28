package com.project.bookingservice.scheduler;

import com.project.bookingservice.outbox.publisher.OutboxPublisher;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Fixed delay plus the Worker's instance guard prevents overlapping local batches. */
@Component
@ConditionalOnProperty(prefix = "booking.outbox.publisher", name = "enabled", havingValue = "true")
public class OutboxPublisherJob {

    private final OutboxPublisher publisher;

    public OutboxPublisherJob(OutboxPublisher publisher) {
        this.publisher = publisher;
    }

    @Scheduled(fixedDelayString = "${booking.outbox.publisher.fixed-delay:1s}",
            initialDelayString = "${booking.outbox.publisher.initial-delay:1s}")
    public void publish() {
        publisher.publishBatch();
    }
}
