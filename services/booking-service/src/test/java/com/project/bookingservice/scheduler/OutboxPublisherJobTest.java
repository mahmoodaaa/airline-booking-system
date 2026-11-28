package com.project.bookingservice.scheduler;

import com.project.bookingservice.outbox.publisher.OutboxPublisher;
import com.project.bookingservice.service.BookingExpirationService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** Uses the real Spring scheduler and application property file, with network work at a mock boundary. */
class OutboxPublisherJobTest {

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class Scheduling {}

    private ApplicationContextRunner context(OutboxPublisher publisher, BookingExpirationService expiry) {
        return new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
                .withUserConfiguration(Scheduling.class, OutboxPublisherJob.class, BookingCleanupJob.class)
                .withBean(OutboxPublisher.class, () -> publisher)
                .withBean(BookingExpirationService.class, () -> expiry);
    }

    @Test
    void publisherIsDisabledByDefault() {
        OutboxPublisher publisher = mock(OutboxPublisher.class);
        context(publisher, mock(BookingExpirationService.class)).run(ctx -> {
            assertThat(ctx).hasNotFailed().doesNotHaveBean(OutboxPublisherJob.class);
            assertThat(ctx.getEnvironment().getProperty("booking.outbox.publisher.enabled")).isEqualTo("false");
            verifyNoInteractions(publisher);
        });
    }

    @Test
    void enabledFixedDelayDoesNotOverlap_andCleanupCanRunDuringBlockedPublisher() {
        OutboxPublisher publisher = mock(OutboxPublisher.class);
        BookingExpirationService expiry = mock(BookingExpirationService.class);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maximum = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger cleanupCalls = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            cleanupCalls.incrementAndGet();
            return null;
        }).when(expiry).expireDueBookings();
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            maximum.accumulateAndGet(active.incrementAndGet(), Math::max);
            calls.incrementAndGet();
            entered.countDown();
            try {
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                active.decrementAndGet();
            }
            return null;
        }).when(publisher).publishBatch();

        context(publisher, expiry).withPropertyValues("booking.outbox.publisher.enabled=true",
                "booking.outbox.publisher.fixed-delay=20ms", "booking.outbox.publisher.initial-delay=20ms")
                .run(ctx -> {
                    try {
                        assertThat(ctx).hasNotFailed().hasSingleBean(OutboxPublisherJob.class);
                        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                        ThreadPoolTaskScheduler scheduler = ctx.getBean("taskScheduler", ThreadPoolTaskScheduler.class);
                        assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(2);
                        int before = cleanupCalls.get();
                        // Exercise the real cleanup callback on the production scheduler while Publisher is blocked.
                        scheduler.schedule(ctx.getBean(BookingCleanupJob.class)::cleanup, Instant.now());
                        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(cleanupCalls.get()).isGreaterThan(before));
                        await().during(Duration.ofMillis(150)).atMost(Duration.ofSeconds(2))
                                .untilAsserted(() -> assertThat(calls.get()).isEqualTo(1));
                        release.countDown();
                        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(calls.get()).isGreaterThanOrEqualTo(2));
                        assertThat(maximum.get()).isEqualTo(1);
                    } finally {
                        release.countDown();
                    }
                });
    }

    @Test
    void scheduledFailureDoesNotCancelFuturePolls() {
        OutboxPublisher publisher = mock(OutboxPublisher.class);
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException("test-only transient poll failure");
            return null;
        }).when(publisher).publishBatch();
        context(publisher, mock(BookingExpirationService.class))
                .withPropertyValues("booking.outbox.publisher.enabled=true", "booking.outbox.publisher.fixed-delay=20ms",
                        "booking.outbox.publisher.initial-delay=20ms")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(calls.get()).isGreaterThanOrEqualTo(2));
                });
    }
}
