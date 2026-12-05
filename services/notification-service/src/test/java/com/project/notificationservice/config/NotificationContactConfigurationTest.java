package com.project.notificationservice.config;

import com.project.notificationservice.service.NotificationContactService;
import com.project.notificationservice.service.impl.NotificationContactServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationContactConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(NotificationFoundationConfiguration.class, NotificationContactServiceImpl.class)
            .withBean(ObjectMapper.class, () -> JsonMapper.builder().build());

    @Test
    void disabledLookupNeedsNoSigningKeyOrAuthAvailability() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(NotificationContactService.class);
        });
    }

    @Test
    void enabledLookupRequiresARealConfiguredSigningKey() {
        runner.withPropertyValues("notification.contact.enabled=true").run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"notification.contact.connect-timeout=0ms", "notification.contact.request-timeout=31s",
            "notification.contact.base-url=file:///private", "notification.contact.base-url=http://user:password@localhost",
            "notification.contact.base-url=http://localhost/unexpected-path"})
    void enabledLookupRejectsUnsafeConfiguration(String property) {
        runner.withPropertyValues("notification.contact.enabled=true",
                "notification.contact.jwt-secret=contact-configuration-test-key-at-least-256-bits", property)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void enablingContactDoesNotConnectToAuthDuringStartup() {
        runner.withPropertyValues("notification.contact.enabled=true", "notification.contact.base-url=http://127.0.0.1:1",
                "notification.contact.jwt-secret=contact-configuration-test-key-at-least-256-bits")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(NotificationContactService.class);
                });
    }
}
