package com.project.notificationservice.delivery.smtp;

import com.project.notificationservice.config.NotificationDeliveryProperties;
import com.project.notificationservice.delivery.NotificationDeliveryPolicy;
import com.project.notificationservice.delivery.model.DeliveryClaim;
import com.project.notificationservice.delivery.model.PreparedEmail;
import com.project.notificationservice.delivery.model.SmtpResult;
import jakarta.annotation.PreDestroy;
import jakarta.mail.Address;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.DependsOn;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One recipient; the same SMTP acceptance semantics for local and explicitly activated real delivery. */
@Component
@DependsOn("notificationDestinationSafety")
@ConditionalOnProperty(name = "notification.delivery.enabled", havingValue = "true")
public class SmtpEmailSender {
    private static final Logger LOG = LoggerFactory.getLogger(SmtpEmailSender.class);
    private final JavaMailSenderImpl mail;
    private final NotificationDeliveryProperties settings;
    private final NotificationDeliveryPolicy policy;
    // No queue: a stuck old SMTP operation must not build an unbounded send backlog.
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "notification-smtp");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    public SmtpEmailSender(JavaMailSenderImpl mail, NotificationDeliveryProperties settings,NotificationDeliveryPolicy policy) {
        this.mail = mail;
        this.settings = settings;
        this.policy = policy;
        policy.validateSettings(); policy.validateTransport(mail);
    }

    public SmtpResult send(DeliveryClaim claim, PreparedEmail email) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("SMTP must run outside a database transaction");
        }
        if (Thread.currentThread().isInterrupted()) return SmtpResult.UNKNOWN;
        if(policy.suppression(claim,email)!=null) return SmtpResult.REJECTED;
        final Future<SmtpResult> result;
        try {
            result = executor.submit(() -> transmit(claim, email));
        } catch (RejectedExecutionException ex) {
            return SmtpResult.RETRY; // This task was never submitted; SMTP cannot have begun.
        }
        try {
            return result.get(settings.smtpDeadline().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            logFailure("INTERRUPTED", ex);
            result.cancel(true);
            Thread.currentThread().interrupt();
            return SmtpResult.UNKNOWN;
        } catch (TimeoutException ex) {
            logFailure("DEADLINE", ex);
            result.cancel(true);
            return SmtpResult.UNKNOWN; // Cancellation does not prove non-acceptance.
        } catch (ExecutionException ex) {
            logFailure("EXECUTION", ex);
            return SmtpResult.UNKNOWN;
        }
    }

    private SmtpResult transmit(DeliveryClaim claim, PreparedEmail email) {
        final jakarta.mail.internet.MimeMessage message;
        final Address[] recipient;
        try {
            message = mail.createMimeMessage();
            var helper = new MimeMessageHelper(message, true, StandardCharsets.UTF_8.name());
            helper.setValidateAddresses(true);
            helper.setFrom(policy.sender());
            helper.setTo(email.recipient());
            helper.setSubject(email.subject());
            if (email.html() == null) helper.setText(email.text());
            else helper.setText(email.text(), email.html());
            message.setSentDate(Date.from(claim.occurredAt()));
            message.saveChanges();
            // saveChanges normally generates a new Message-ID. Set the durable value AFTER it.
            message.setHeader("Message-ID", claim.messageId());
            recipient = message.getRecipients(Message.RecipientType.TO);
            if (recipient == null || recipient.length != 1 || !(recipient[0] instanceof InternetAddress)) {
                return SmtpResult.REJECTED;
            }
        } catch (MessagingException | RuntimeException ex) {
            logFailure("BUILD_MESSAGE", ex);
            return SmtpResult.REJECTED; // MIME construction failed before ANY network call.
        }

        Transport transport = null;
        try {
            try {
                transport = mail.getSession().getTransport("smtp");
                transport.connect(mail.getHost(), mail.getPort(), mail.getUsername(), mail.getPassword());
            } catch (AuthenticationFailedException ex) {
                logFailure("CONNECT_AUTH", ex);
                return SmtpResult.REJECTED;
            } catch (MessagingException ex) {
                logFailure("CONNECT", ex);
                return SmtpResult.RETRY; // No sendMessage has been called.
            }
            try {
                transport.sendMessage(message, recipient);
                return SmtpResult.ACCEPTED; // final DATA acknowledgement was received.
            } catch (MessagingException ex) {
                logFailure("SEND", ex);
                return classifySendFailure(ex);
            } catch (RuntimeException ex) {
                logFailure("SEND", ex);
                return SmtpResult.UNKNOWN;
            }
        } finally {
            if (transport != null) {
                try { transport.close(); } catch (MessagingException | RuntimeException ignored) {
                    // QUIT/close failure cannot undo a confirmed DATA ACK.
                }
            }
        }
    }

    private static void logFailure(String stage, Exception failure) {
        Throwable root = failure;
        for (int depth = 0; depth < 16; depth++) {
            Throwable next = root.getCause();
            if (next == null && root instanceof MessagingException messaging) next = messaging.getNextException();
            if (next == null || next == root) break;
            root = next;
        }
        // Never pass exception messages, SMTP responses, addresses, credentials or the throwable itself.
        LOG.warn("SMTP failure: stage={} exceptionType={} rootCauseType={}",
                stage, failure.getClass().getSimpleName(), root.getClass().getSimpleName());
    }

    static SmtpResult classifySendFailure(MessagingException error) {
        // Never infer safe retry from a generic MailSendException, IOException or timeout.
        Exception current = error;
        for (int depth = 0; current != null && depth < 16; depth++) {
            if (current instanceof SendFailedException failure && failure.getValidSentAddresses() != null
                    && failure.getValidSentAddresses().length > 0) return SmtpResult.UNKNOWN;
            int code = 0;
            String command = null;
            if (current instanceof SMTPSendFailedException failure) {
                code = failure.getReturnCode();
                command = failure.getCommand();
            } else if (current instanceof SMTPAddressFailedException failure) {
                code = failure.getReturnCode();
                command = failure.getCommand();
            }
            if (command != null && (command.equals(".") || command.equals("DATA")
                    || command.startsWith("MAIL FROM:") || command.startsWith("RCPT TO:"))) {
                if (code >= 400 && code < 500) return SmtpResult.RETRY;
                if (code >= 500 && code < 600) return SmtpResult.REJECTED;
            }
            current = current instanceof MessagingException messaging ? messaging.getNextException() : null;
        }
        return SmtpResult.UNKNOWN;
    }

    @PreDestroy
    public void stop() { executor.shutdownNow(); }
}
