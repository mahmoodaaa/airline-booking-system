package com.project.notificationservice;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.project.notificationservice.EventFixtures.event;
import static com.project.notificationservice.EventFixtures.record;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** No manual listener start: the explicit flag must activate normal Spring lifecycle startup. */
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(classes = NotificationServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"notification.consumer.enabled=true", "debug=false",
                "notification.consumer.group-id=notification-autostart-it", "spring.kafka.listener.auto-startup=false",
                "logging.level.org.apache.kafka=ERROR", "logging.level.org.springframework.kafka=ERROR"})
class NotificationKafkaAutoStartupIT {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12-alpine3.23")
            .withDatabaseName("notification_db").withUsername("test").withPassword("test");
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.2.1")
            .withEnv("KAFKA_HEAP_OPTS", "-Xms256m -Xmx512m")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")
            .withEnv("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.mail.port", () -> "1");
    }

    @BeforeAll
    static void provisionTopics() throws Exception {
        try (var admin = admin()) {
            admin.createTopics(List.of(new NewTopic("booking.events.v1", 1, (short) 1),
                    new NewTopic("payment.events.v1", 1, (short) 1))).all().get(15, TimeUnit.SECONDS);
        }
    }

    @Autowired KafkaListenerEndpointRegistry registry;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;

    @Test
    void explicitFlagAutomaticallyStartsListenerAndCommitsBothTopicsWithoutManualStart() throws Exception {
        var listener = registry.getListenerContainer("notification-events");
        assertThat(listener).isNotNull();
        assertThat(listener.isRunning()).isTrue();
        await().atMost(Duration.ofSeconds(20)).until(() -> listener.getAssignedPartitions() != null
                && listener.getAssignedPartitions().size() == 2);
        try (var producer = new KafkaProducer<byte[], byte[]>(Map.of("bootstrap.servers", KAFKA.getBootstrapServers(),
                "key.serializer", ByteArraySerializer.class, "value.serializer", ByteArraySerializer.class,
                "acks", "all", "max.block.ms", 5000)); var admin = admin()) {
            for (String type : List.of("BookingCancelled", "PaymentSucceeded")) {
                var input = record(mapper, event(mapper, type), 0);
                producer.send(new ProducerRecord<>(input.topic(), 0, input.key(), input.value())).get(10, TimeUnit.SECONDS);
            }
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM consumed_events", Integer.class)).isEqualTo(2);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM email_notifications WHERE status='PENDING' AND prepared_at IS NULL", Integer.class)).isEqualTo(2);
                var offsets = admin.listConsumerGroupOffsets("notification-autostart-it")
                        .partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS);
                assertThat(offsets).containsKeys(new TopicPartition("booking.events.v1", 0), new TopicPartition("payment.events.v1", 0));
                assertThat(offsets.get(new TopicPartition("booking.events.v1", 0)).offset()).isEqualTo(1);
                assertThat(offsets.get(new TopicPartition("payment.events.v1", 0)).offset()).isEqualTo(1);
            });
        }
    }

    private static AdminClient admin() {
        return AdminClient.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers(),
                "default.api.timeout.ms", 10000, "request.timeout.ms", 10000));
    }
}
