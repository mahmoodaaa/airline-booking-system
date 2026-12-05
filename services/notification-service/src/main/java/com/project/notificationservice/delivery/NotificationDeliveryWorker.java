package com.project.notificationservice.delivery;

import com.project.notificationservice.delivery.model.DeliveryClaim;
import com.project.notificationservice.delivery.model.PreparedEmail;
import com.project.notificationservice.delivery.model.SmtpResult;
import com.project.notificationservice.delivery.smtp.SmtpEmailSender;
import com.project.notificationservice.delivery.store.JdbcNotificationDeliveryStore;
import com.project.notificationservice.service.NotificationContactService;
import com.project.notificationservice.service.NotificationTemplateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.atomic.AtomicBoolean;

import static com.project.notificationservice.delivery.store.JdbcNotificationDeliveryStore.PreparationResult.*;

@Component
@ConditionalOnProperty(name = "notification.delivery.enabled", havingValue = "true")
public class NotificationDeliveryWorker {
    private static final Logger LOG = LoggerFactory.getLogger(NotificationDeliveryWorker.class);
    private final JdbcNotificationDeliveryStore store;
    private final NotificationContactService contacts;
    private final NotificationTemplateService templates;
    private final SmtpEmailSender smtp;
    private final NotificationDeliveryPolicy policy;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile boolean stopping;

    public NotificationDeliveryWorker(JdbcNotificationDeliveryStore store, NotificationContactService contacts,
            NotificationTemplateService templates, SmtpEmailSender smtp,NotificationDeliveryPolicy policy) {
        this.store = store;
        this.contacts = contacts;
        this.templates = templates;
        this.smtp = smtp;
        this.policy = policy;
    }

    public void runOnce() {
        // Reject ambient transactions instead of suspending them around network I/O.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Notification delivery must run outside a database transaction");
        }
        if (stopping || Thread.currentThread().isInterrupted() || !running.compareAndSet(false, true)) return;
        DeliveryClaim claim = null;
        String stage = "CLAIM";
        try {
            store.recoverExpired();
            if (stopping || Thread.currentThread().isInterrupted()) return;
            claim = store.claim().orElse(null); // REQUIRES_NEW proxy returns only after COMMIT.
            if (claim == null || stopping || Thread.currentThread().isInterrupted()) return;
            stage = "PREPARATION";
            PreparedEmail email = claim.snapshot();
            String suppression=policy.suppression(claim,email);
            if(suppression!=null) { store.finishPreparation(claim,SKIPPED,suppression); return; }
            if (email == null) {
                var contact = contacts.resolve(claim.userId());
                if (contact.outcome() != com.project.notificationservice.contact.ContactResolution.Outcome.AVAILABLE) {
                    var decision = switch (contact.outcome()) {
                        case RETRY -> RETRY;
                        case SKIPPED -> SKIPPED;
                        default -> FAILED;
                    };
                    store.finishPreparation(claim, decision, contact.reasonCode());
                    return;
                }
                try {
                    if (claim.templateVersion() != 1) throw new IllegalArgumentException("Unsupported template version");
                    var rendered = templates.render(claim.templateCode(), claim.occurredAt(), claim.payload());
                    email = new PreparedEmail(contact.email(), rendered.subject(), rendered.textBody(), rendered.htmlBody());
                } catch (IllegalArgumentException ex) {
                    store.finishPreparation(claim, FAILED, "TEMPLATE_INVALID");
                    return;
                }
            }
            if (stopping || Thread.currentThread().isInterrupted()) return;
            suppression=policy.suppression(claim,email);
            if(suppression!=null) { store.finishPreparation(claim,SKIPPED,suppression); return; }
            stage = "SENDING_COMMIT";
            if (!store.startSending(claim, email)) return; // CAS loss OR expired preparation: never send.
            if (stopping || Thread.currentThread().isInterrupted()) return; // recover conservatively as UNKNOWN.
            stage = "SMTP";
            SmtpResult outcome;
            try {
                outcome = smtp.send(claim, email);
            } catch (RuntimeException ex) {
                outcome = SmtpResult.UNKNOWN; // No generic Java failure proves non-acceptance.
            }
            stage = "RESULT_COMMIT";
            store.finishSending(claim, outcome); // No catch here that can turn a DB failure into SMTP retry.
        } catch (RuntimeException ex) {
            // No Throwable/message: database errors can include complete recipient/content snapshots.
            LOG.warn("Notification delivery deferred: stage={} notificationId={} failureType={}",
                    stage, claim == null ? null : claim.notificationId(), ex.getClass().getSimpleName());
            // Leave durable lease/state untouched. PREPARING recovers safely; SENDING -> UNKNOWN.
        } finally {
            running.set(false);
        }
    }

    @EventListener(ContextClosedEvent.class)
    public void stop() { stopping = true; }
}
