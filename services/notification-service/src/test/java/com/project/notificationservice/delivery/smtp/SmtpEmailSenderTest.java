package com.project.notificationservice.delivery.smtp;

import com.project.notificationservice.config.NotificationDeliveryProperties;
import com.project.notificationservice.delivery.DeliveryTestFixtures;
import com.project.notificationservice.delivery.model.DeliveryClaim;
import com.project.notificationservice.delivery.model.PreparedEmail;
import com.project.notificationservice.delivery.model.SmtpResult;
import jakarta.mail.MessagingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.MailPreparationException;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

@ExtendWith(OutputCaptureExtension.class)
class SmtpEmailSenderTest {
    private final PreparedEmail email = new PreparedEmail("customer@example.invalid", "A safe subject", "Stored text", "<p>Stored text</p>");
    private final DeliveryClaim claim = new DeliveryClaim(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            "BookingCancelled", 1, "{}", Instant.parse("2026-11-28T12:13:14Z"),
            "<stable@notifications.airline.invalid>", 1, email,"local-mailpit",Instant.parse("2026-11-28T12:13:14Z"));

    @ParameterizedTest
    @CsvSource({"ACCEPT,ACCEPTED", "TEMPORARY_RCPT,RETRY", "PERMANENT_RCPT,REJECTED",
            "TEMPORARY_DATA,RETRY", "DROP_AFTER_DATA,UNKNOWN"})
    void interpretsActualSmtpDialoguesConservatively(ControlledSmtpServer.Mode mode, SmtpResult expected) throws Exception {
        try (var server = new ControlledSmtpServer(mode)) {
            var sender = sender(server.port(), Duration.ofSeconds(3));
            try {
                assertThat(sender.send(claim, email)).isEqualTo(expected);
                if (server.messages.get() > 0) {
                    assertThat(server.bodies.get(0)).contains("Message-ID: " + claim.messageId(), "Stored text");
                }
            } finally { sender.stop(); }
        }
    }

    @Test
    void diagnosticsReportStageAndClassesWithoutPrivateExceptionText(CapturedOutput output) {
        var mail = new JavaMailSenderImpl() {
            @Override public jakarta.mail.internet.MimeMessage createMimeMessage() {
                throw new MailPreparationException("private-smtp-login-and-key",
                        new IllegalArgumentException("private-recipient-and-provider-response"));
            }
        };
        mail.setHost("127.0.0.1"); mail.setPort(1);
        for (String timeout : new String[]{"connectiontimeout", "timeout", "writetimeout"}) {
            mail.getJavaMailProperties().setProperty("mail.smtp." + timeout, "3000");
        }
        var settings = new NotificationDeliveryProperties(Duration.ofSeconds(60), Duration.ofSeconds(60),
                Duration.ofSeconds(3), Duration.ofSeconds(10), Duration.ofMinutes(15), 1, Duration.ofSeconds(1));
        var sender = new SmtpEmailSender(mail, settings, DeliveryTestFixtures.localPolicy());
        try {
            assertThat(sender.send(claim, email)).isEqualTo(SmtpResult.REJECTED);
            assertThat(output.getAll()).contains("stage=BUILD_MESSAGE", "exceptionType=MailPreparationException",
                    "rootCauseType=IllegalArgumentException");
            assertThat(output.getAll()).doesNotContain("private-smtp-login-and-key",
                    "private-recipient-and-provider-response");
        } finally { sender.stop(); }
    }

    @Test
    void totalDeadlineAndInterruptionRemainUnknownAfterData() throws Exception {
        try (var server = new ControlledSmtpServer(ControlledSmtpServer.Mode.HOLD_AFTER_DATA)) {
            var sender = sender(server.port(), Duration.ofSeconds(1));
            try {
                var result = CompletableFuture.supplyAsync(() -> sender.send(claim, email));
                assertThat(server.dataReceived.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(result.get(3, TimeUnit.SECONDS)).isEqualTo(SmtpResult.UNKNOWN);
                assertThat(server.messages).hasValue(1);
            } finally { sender.stop(); }
        }
        try (var server = new ControlledSmtpServer(ControlledSmtpServer.Mode.HOLD_AFTER_DATA)) {
            var sender = sender(server.port(), Duration.ofSeconds(5));
            var result = new CompletableFuture<SmtpResult>();
            var interrupted = new CompletableFuture<Boolean>();
            var thread = new Thread(() -> { result.complete(sender.send(claim, email)); interrupted.complete(Thread.currentThread().isInterrupted()); });
            try {
                thread.start();
                assertThat(server.dataReceived.await(3, TimeUnit.SECONDS)).isTrue();
                thread.interrupt();
                assertThat(result.get(3, TimeUnit.SECONDS)).isEqualTo(SmtpResult.UNKNOWN);
                assertThat(interrupted.get(3, TimeUnit.SECONDS)).isTrue();
            } finally { server.release.countDown(); sender.stop(); thread.join(3000); }
        }
    }

    @Test
    void refusesAmbientTransactionBeforeSubmission() {
        var sender = sender(1, Duration.ofSeconds(1));
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> sender.send(claim, email)).isInstanceOf(IllegalStateException.class);
        } finally { TransactionSynchronizationManager.clear(); sender.stop(); }
    }

    @Test
    void genericJavaFailureNeverProvesSafeRetry() {
        assertThat(SmtpEmailSender.classifySendFailure(new MessagingException("private diagnostic")))
                .isEqualTo(SmtpResult.UNKNOWN);
    }

    @Test
    void shutdownRejectsNewSubmissionWithoutNetwork() {
        var sender = sender(1, Duration.ofSeconds(1));
        sender.stop();
        assertThat(sender.send(claim, email)).isEqualTo(SmtpResult.RETRY);
    }

    public static SmtpEmailSender sender(int port, Duration deadline) {
        var mail = new JavaMailSenderImpl();
        mail.setHost("127.0.0.1"); mail.setPort(port);
        for (var property : new String[]{"connectiontimeout", "timeout", "writetimeout"}) {
            mail.getJavaMailProperties().setProperty("mail.smtp." + property, "3000");
        }
        mail.getJavaMailProperties().setProperty("mail.smtp.quitwait", "false");
        return new SmtpEmailSender(mail, new NotificationDeliveryProperties(Duration.ofSeconds(60),
                Duration.ofSeconds(60), deadline, Duration.ofSeconds(10), Duration.ofMinutes(15), 5, Duration.ofSeconds(1)),DeliveryTestFixtures.localPolicy());
    }
}
