package com.project.notificationservice.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.*;

class RealSmtpConfigurationTest {
    static String[] settings(int port) {
        return new String[]{"notification.delivery.mode=REAL_SMTP","notification.delivery.destination-id=real-smtp-fixture-v1",
                "notification.delivery.real-enabled=true","notification.delivery.sender=sender@example.test","notification.delivery.sender-verified=true",
                "notification.delivery.recipient-allowlist=recipient@example.test","notification.delivery.email-not-before=2026-12-02T00:00:00Z",
                "spring.mail.host=localhost","spring.mail.port="+port,"spring.mail.username=fixture-user","spring.mail.password=fixture-password",
                "spring.mail.properties.mail.smtp.auth=true","spring.mail.properties.mail.smtp.starttls.enable=true",
                "spring.mail.properties.mail.smtp.starttls.required=true","spring.mail.properties.mail.smtp.ssl.checkserveridentity=true"};
    }
    private ApplicationContextRunner valid() {
        return new ApplicationContextRunner().withUserConfiguration(NotificationFoundationConfiguration.class).withPropertyValues(settings(587));
    }

    @Test void realConfigurationIsValidatedWithoutContactingAnSmtpServer() { valid().run(context->assertThat(context).hasNotFailed()); }
    @Test void implicitTlsIsSupportedAsAnAlternativeToMandatoryStarttls() {
        valid().withPropertyValues("spring.mail.port=465","spring.mail.properties.mail.smtp.ssl.enable=true",
                "spring.mail.properties.mail.smtp.starttls.enable=false","spring.mail.properties.mail.smtp.starttls.required=false")
                .run(context->assertThat(context).hasNotFailed());
    }
    @Test void selectingRealModeAloneCannotActivateAnything() {
        new ApplicationContextRunner().withUserConfiguration(NotificationFoundationConfiguration.class)
                .withPropertyValues("notification.delivery.mode=REAL_SMTP").run(context->assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings={"notification.delivery.real-enabled=false","notification.delivery.destination-id=local-mailpit",
            "notification.delivery.destination-id=","notification.delivery.sender=","notification.delivery.sender=Name <sender@example.test>",
            "notification.delivery.sender-verified=false","notification.delivery.sender=airline@notifications.airline.invalid",
            "notification.delivery.recipient-allowlist=","notification.delivery.recipient-allowlist=*@gmail.com",
            "notification.delivery.recipient-allowlist=one@example.test,two@example.test","notification.delivery.email-not-before=",
            "notification.delivery.email-not-before=now","notification.delivery.email-not-before=2026-12-02T00:00:00+00:00",
            "spring.mail.host=","spring.mail.port=0","spring.mail.username=","spring.mail.password=",
            "spring.mail.properties.mail.smtp.auth=false","spring.mail.properties.mail.smtp.starttls.required=false",
            "spring.mail.properties.mail.smtp.starttls.enable=false","spring.mail.properties.mail.smtp.ssl.checkserveridentity=false",
            "spring.mail.properties.mail.smtp.ssl.enable=true","spring.mail.properties.mail.smtp.ssl.trust=*",
            "spring.mail.properties.mail.smtp.ssl.protocols=TLSv1.1","spring.mail.properties.mail.smtp.ssl.protocols=",
            "spring.mail.properties.mail.smtp.ssl.socketFactory.class=unsafe.CustomFactory","spring.mail.properties.mail.smtp.proxy.host=other.example.test",
            "spring.mail.jndi-name=java:unsafe","spring.mail.ssl.enabled=true","spring.mail.ssl.bundle=custom",
            "spring.mail.properties.mail.smtp.sendpartial=true","spring.mail.properties.mail.debug=true",
            "spring.mail.properties.mail.debug.auth=true","spring.mail.properties.mail.debug.auth.password=true"})
    void inconsistentOrUnsafeRealConfigurationFailsClosed(String setting) {
        valid().withPropertyValues(setting).run(context->{
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
        });
    }

    @Test void policyConfigurationDoesNotExposeAddressesInToString() {
        valid().run(context->assertThat(context.getBean(NotificationSmtpProperties.class).toString())
                .doesNotContain("recipient@example.test","sender@example.test","fixture-password"));
    }
}
