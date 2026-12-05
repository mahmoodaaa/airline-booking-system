package com.project.notificationservice.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationFoundationConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(NotificationFoundationConfiguration.class);

    @Test
    void defaultsDisableIngestionAndDeliveryAndSelectMailpitOnly() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            var properties = context.getBean(NotificationProperties.class);
            assertThat(properties.consumer().enabled()).isFalse();
            assertThat(properties.delivery().enabled()).isFalse();
            assertThat(properties.delivery().mode()).isEqualTo("LOCAL_MAILPIT");
            assertThat(properties.delivery().destinationId()).isEqualTo("local-mailpit");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "127.0.0.1", "::1", "mailpit"})
    void acceptsOnlyLocalMailpitHosts(String host) {
        runner.withPropertyValues("spring.mail.host=" + host, "spring.mail.port=1025")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "notification.delivery.enabled=true",
            "notification.consumer.group-id=",
            "notification.consumer.retry-delay=0ms",
            "notification.consumer.retry-delay=61s",
            "notification.delivery.mode=REAL_SMTP",
            "notification.delivery.destination-id=production",
            "spring.mail.host=smtp.example.com",
            "spring.mail.host=",
            "spring.mail.port=0",
            "spring.mail.port=65536",
            "spring.mail.test-connection=true",
            "spring.mail.properties.mail.smtp.connectiontimeout=0",
            "spring.mail.properties.mail.smtp.timeout=-1",
            "spring.mail.properties.mail.smtp.writetimeout=30001",
            "notification.delivery.sending-lease=30s",
            "notification.delivery.preparation-lease=10s",
            "notification.delivery.smtp-deadline=0s",
            "notification.delivery.poll-delay=0ms",
            "notification.delivery.max-attempts=0",
            "notification.delivery.retry-delay=0ms",
            "notification.delivery.max-retry-delay=1ms",
            "spring.mail.protocol=smtps",
            "spring.mail.properties.mail.smtp.proxy.host=external.example",
            "spring.mail.properties.mail.smtp.socketFactory.class=example.Redirect",
            "spring.mail.properties.mail.smtp.sendpartial=true",
            "spring.mail.properties.mail.smtp.reportsuccess=true",
            "spring.mail.properties.mail.debug=true"
    })
    void failsClosedForUnsafeSettings(String setting) {
        runner.withPropertyValues(setting).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
        });
    }

    @Test
    void checksEffectiveSpringMailPropertiesRatherThanAnotherNotificationSetting() {
        runner.withPropertyValues("notification.smtp.host=localhost", "spring.mail.host=smtp.example.com")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void permitsExplicitIngestionEnablementWhileDeliveryStaysDisabled() {
        runner.withPropertyValues("notification.consumer.enabled=true").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(NotificationProperties.class).consumer().enabled()).isTrue();
            assertThat(context.getBean(NotificationProperties.class).delivery().enabled()).isFalse();
        });
    }

    @Test
    void permitsExplicitLocalDeliveryWithContactResolution() {
        runner.withPropertyValues("notification.delivery.enabled=true", "notification.contact.enabled=true")
                .run(context -> assertThat(context).hasNotFailed());
    }
}
