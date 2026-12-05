package com.project.notificationservice.config;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.ContainerPausingBackOffHandler;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerContainerPauseService;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.backoff.FixedBackOff;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

@Configuration(proxyBeanMethods = false)
@EnableKafka
@ConditionalOnProperty(name = "notification.consumer.enabled", havingValue = "true")
public class NotificationKafkaConfiguration {

    @Bean
    ThreadPoolTaskScheduler notificationKafkaRetryScheduler() {
        // Kafka pause/resume timer only; no email delivery scheduling exists.
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("notification-kafka-retry-");
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    @Bean
    DefaultErrorHandler notificationKafkaErrorHandler(KafkaListenerEndpointRegistry registry,
            ThreadPoolTaskScheduler notificationKafkaRetryScheduler, NotificationProperties properties) {
        var pause = new ListenerContainerPauseService(registry, notificationKafkaRetryScheduler);
        var handler = new DefaultErrorHandler((record, exception) -> {
            throw new IllegalStateException("Notification ingestion recovery cannot skip a record");
        }, new FixedBackOff(properties.consumer().retryDelay().toMillis(), FixedBackOff.UNLIMITED_ATTEMPTS),
                new ContainerPausingBackOffHandler(pause));
        handler.setClassifications(Map.of(), true); // Replace default fatal classifications, including wrapped failures.
        handler.setSeekAfterError(true);
        handler.setAckAfterHandle(false);
        handler.setCommitRecovered(false);
        return handler;
    }

    @Bean
    @DependsOn("notificationDestinationSafety")
    ConcurrentKafkaListenerContainerFactory<byte[], byte[]> notificationKafkaListenerContainerFactory(
            KafkaProperties kafkaProperties, NotificationProperties properties, DefaultErrorHandler notificationKafkaErrorHandler) {
        var config = new HashMap<>(kafkaProperties.buildConsumerProperties());
        config.put(ConsumerConfig.GROUP_ID_CONFIG, properties.consumer().groupId());
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, false);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 1);
        var factory = new ConcurrentKafkaListenerContainerFactory<byte[], byte[]>();
        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(config));
        factory.setCommonErrorHandler(notificationKafkaErrorHandler);
        factory.setConcurrency(1);
        factory.setBatchListener(false);
        factory.setAutoStartup(true); // Factory/Listener exist only when the explicit ingestion flag is true.
        var container = factory.getContainerProperties();
        container.setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        container.setAsyncAcks(false);
        container.setSyncCommits(true);
        container.setSyncCommitTimeout(Duration.ofSeconds(5));
        container.setAssignmentCommitOption(ContainerProperties.AssignmentCommitOption.NEVER);
        container.setPollTimeout(250);
        return factory;
    }
}
