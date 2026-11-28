package com.project.paymentservice.outbox.publisher;

import com.project.paymentservice.PaymentServiceApplication;
import com.project.paymentservice.outbox.writer.OutboxAppendRequest;
import com.project.paymentservice.outbox.writer.OutboxWriter;
import com.project.paymentservice.scheduler.OutboxPublisherJob;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Full application startup with real producer configuration, no Kafka broker, and Publisher disabled. */
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(classes = PaymentServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.kafka.bootstrap-servers=localhost:1", "payment.outbox.publisher.enabled=false"})
class OutboxPublisherDisabledIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12-alpine3.23")
            .withDatabaseName("disabled_publisher_test").withUsername("test").withPassword("test");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.baseline-on-migrate", () -> "false");
        registry.add("stripe.secret-key", () -> "sk_test_disposable_not_real");
        registry.add("jwt.secret", () -> "test-secret-value-minimum-256-bits-long-for-hs256");
    }

    @Autowired ApplicationContext context;
    @Autowired OutboxWriter writer;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;

    @Test
    void applicationStartsWithoutKafka_andPendingEventsStayUnclaimed() {
        assertThat(context.getBeansOfType(OutboxPublisherJob.class)).isEmpty();
        assertThat(context.getBean(OutboxPublisher.class)).isNotNull();
        UUID id = UUID.randomUUID();
        OutboxAppendRequest event = new OutboxAppendRequest(id, "PaymentRefunded", 1, "payment-service",
                "PAYMENT", UUID.randomUUID(), "disabled-test:" + id, "payment.events.v1", id.toString(),
                "{}", Instant.parse("2026-10-10T10:15:30Z"));
        new TransactionTemplate(txManager).executeWithoutResult(status -> writer.append(event));
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            assertThat(jdbc.queryForObject("SELECT status FROM outbox_events WHERE event_id = ?", String.class, id))
                    .isEqualTo("PENDING");
            assertThat(jdbc.queryForObject("SELECT attempt_count FROM outbox_events WHERE event_id = ?", Integer.class, id))
                    .isZero();
        });
    }
}
