package com.project.paymentservice.scheduler;

import com.project.paymentservice.outbox.publisher.OutboxPublisher;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

class OutboxPublisherJobTest {
    @Configuration(proxyBeanMethods = false) @EnableScheduling
    static class Scheduling {}

    private ApplicationContextRunner context(OutboxPublisher publisher) {
        return new ApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
                .withUserConfiguration(Scheduling.class, OutboxPublisherJob.class)
                .withBean(OutboxPublisher.class, () -> publisher);
    }

    @Test void disabledByDefault() {
        OutboxPublisher publisher = mock(OutboxPublisher.class);
        context(publisher).run(ctx -> {
            assertThat(ctx).hasNotFailed().doesNotHaveBean(OutboxPublisherJob.class);
            assertThat(ctx.getEnvironment().getProperty("payment.outbox.publisher.enabled")).isEqualTo("false");
            verifyNoInteractions(publisher);
        });
    }

    @Test void enabledFixedDelayWaitsForCompletionWithoutTransactionOrOverlap() {
        OutboxPublisher publisher = mock(OutboxPublisher.class);
        AtomicInteger calls = new AtomicInteger(), active = new AtomicInteger(), maximum = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            maximum.accumulateAndGet(active.incrementAndGet(), Math::max);
            try { calls.incrementAndGet(); entered.countDown(); release.await(5, TimeUnit.SECONDS); }
            finally { active.decrementAndGet(); }
            return null;
        }).when(publisher).publishBatch();
        context(publisher).withPropertyValues("payment.outbox.publisher.enabled=true",
                "payment.outbox.publisher.fixed-delay=20ms", "payment.outbox.publisher.initial-delay=20ms")
                .run(ctx -> {
                    try {
                        assertThat(ctx).hasNotFailed().hasSingleBean(OutboxPublisherJob.class);
                        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                        await().during(Duration.ofMillis(150)).atMost(Duration.ofSeconds(2))
                                .untilAsserted(() -> assertThat(calls.get()).isEqualTo(1));
                        release.countDown();
                        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(calls.get()).isGreaterThan(1));
                        assertThat(maximum.get()).isEqualTo(1);
                    } finally { release.countDown(); }
                });
    }

    @Test void transientFailureDoesNotCancelFuturePolls() {
        OutboxPublisher publisher = mock(OutboxPublisher.class);
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException("Test-only poll failure");
            return null;
        }).when(publisher).publishBatch();
        context(publisher).withPropertyValues("payment.outbox.publisher.enabled=true",
                "payment.outbox.publisher.fixed-delay=20ms", "payment.outbox.publisher.initial-delay=20ms")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(calls.get()).isGreaterThanOrEqualTo(2));
                });
    }
}
