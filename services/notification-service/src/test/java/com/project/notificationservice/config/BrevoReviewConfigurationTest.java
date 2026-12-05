package com.project.notificationservice.config;

import com.project.notificationservice.delivery.NotificationDeliveryPolicy;
import com.project.notificationservice.delivery.NotificationDeliveryWorker;
import com.project.notificationservice.delivery.smtp.SmtpEmailSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import java.nio.file.*;
import java.util.Properties;
import static org.assertj.core.api.Assertions.*;

/** Validates the shipped Brevo template with FAKE values, no DataSource, sender, DNS or SMTP I/O. */
class BrevoReviewConfigurationTest {
    private ApplicationContextRunner runner() throws Exception {
        Properties p=new Properties();try(var input=Files.newInputStream(Path.of("../../docs/SPRINT-7/examples/brevo-review.properties"))){p.load(input);}
        String[] settings=p.stringPropertyNames().stream().map(key->key+"="+p.getProperty(key)).toArray(String[]::new);
        return new ApplicationContextRunner().withUserConfiguration(NotificationFoundationConfiguration.class).withPropertyValues(settings)
                .withPropertyValues("NOTIFICATION_SMTP_USERNAME=public-fixture-login@example.test","NOTIFICATION_SMTP_PASSWORD=public-fixture-smtp-key",
                        "NOTIFICATION_SMTP_FROM=verified-fixture@example.test","NOTIFICATION_SMTP_SENDER_VERIFIED=true",
                        "NOTIFICATION_REAL_RECIPIENT_ALLOWLIST=recipient@example.test","NOTIFICATION_EMAIL_NOT_BEFORE=2026-12-04T00:00:00Z");
    }
    @Test void shippedReviewDefaultsCannotActivateRealMode()throws Exception {
        runner().run(c->{assertThat(c).hasFailed();assertThat(c.getStartupFailure()).hasRootCauseMessage("Real SMTP requires explicit activation");});
    }
    @Test void explicitFakeReadinessConfigurationPassesWithoutAnyNetworkComponent()throws Exception {
        runner().withPropertyValues("NOTIFICATION_REAL_SMTP_ENABLED=true").run(c->{
            assertThat(c).hasNotFailed();var p=c.getBean(NotificationProperties.class);
            assertThat(p.consumer().enabled()).isFalse();assertThat(p.delivery().enabled()).isFalse();
            assertThat(p.delivery().destinationId()).isEqualTo("real-smtp-brevo-gmail-review-v1");
            assertThat(c.getBean(NotificationDeliveryPolicy.class).cutoff()).isEqualTo(java.time.Instant.parse("2026-12-04T00:00:00Z"));
            assertThat(c).doesNotHaveBean(SmtpEmailSender.class).doesNotHaveBean(NotificationDeliveryWorker.class);
        });
    }
    @ParameterizedTest @ValueSource(strings={"NOTIFICATION_SMTP_PASSWORD=","NOTIFICATION_SMTP_USERNAME=",
            "NOTIFICATION_SMTP_SENDER_VERIFIED=false","NOTIFICATION_REAL_RECIPIENT_ALLOWLIST=*@gmail.com",
            "NOTIFICATION_EMAIL_NOT_BEFORE=","notification.delivery.destination-id=local-mailpit",
            "spring.mail.properties.mail.smtp.starttls.required=false","spring.mail.properties.mail.smtp.ssl.checkserveridentity=false"})
    void unsafeBrevoOverridesFailClosed(String setting)throws Exception {
        runner().withPropertyValues("NOTIFICATION_REAL_SMTP_ENABLED=true",setting).run(c->assertThat(c).hasFailed());
    }
}
