package com.project.notificationservice.delivery;

import com.project.notificationservice.contact.ContactResolution;
import com.project.notificationservice.delivery.model.DeliveryClaim;
import com.project.notificationservice.delivery.model.PreparedEmail;
import com.project.notificationservice.delivery.model.SmtpResult;
import com.project.notificationservice.delivery.smtp.SmtpEmailSender;
import com.project.notificationservice.delivery.store.JdbcNotificationDeliveryStore;
import com.project.notificationservice.service.NotificationContactService;
import com.project.notificationservice.service.NotificationTemplateService;
import com.project.notificationservice.template.RenderedEmail;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class NotificationDeliveryWorkerTest {
    private final JdbcNotificationDeliveryStore store=mock(JdbcNotificationDeliveryStore.class);
    private final NotificationContactService contacts=mock(NotificationContactService.class);
    private final NotificationTemplateService templates=mock(NotificationTemplateService.class);
    private final SmtpEmailSender smtp=mock(SmtpEmailSender.class);
    private final PreparedEmail email=new PreparedEmail("saved@example.invalid","subject","text","<p>text</p>");
    private final DeliveryClaim claim=new DeliveryClaim(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),
            "BookingCancelled",1,"{}",Instant.parse("2026-12-02T10:00:00Z"),"<stored@example.invalid>",1,null,
            "local-mailpit",Instant.parse("2026-12-02T10:00:00Z"));
    private final NotificationDeliveryWorker worker=new NotificationDeliveryWorker(store,contacts,templates,smtp,DeliveryTestFixtures.localPolicy());

    @BeforeEach void setup() {
        when(store.claim()).thenReturn(Optional.of(claim));
        when(contacts.resolve(claim.userId())).thenReturn(new ContactResolution(ContactResolution.Outcome.AVAILABLE,
                claim.userId(),email.recipient(),"CONTACT_AVAILABLE"));
        when(templates.render(claim.templateCode(),claim.occurredAt(),claim.payload()))
                .thenReturn(new RenderedEmail(claim.templateCode(),1,email.subject(),email.text(),email.html()));
        when(store.startSending(claim,email)).thenReturn(true);
        when(smtp.send(claim,email)).thenReturn(SmtpResult.ACCEPTED);
    }
    @AfterEach void clearInterrupt() { Thread.interrupted(); }

    @Test void strictOrderIsClaimThenPreparationThenSendingCommitThenSmtpThenResult() {
        worker.runOnce();
        var order=inOrder(store,contacts,templates,smtp);
        order.verify(store).recoverExpired(); order.verify(store).claim(); order.verify(contacts).resolve(claim.userId());
        order.verify(templates).render(claim.templateCode(),claim.occurredAt(),claim.payload());
        order.verify(store).startSending(claim,email); order.verify(smtp).send(claim,email);
        order.verify(store).finishSending(claim,SmtpResult.ACCEPTED);
    }

    @Test void failedOrAmbiguousSendingCommitNeverInvokesSmtp(CapturedOutput output) {
        when(store.startSending(claim,email)).thenThrow(new DataAccessResourceFailureException("PRIVATE_SQL_PAYLOAD"));
        worker.runOnce();
        verifyNoInteractions(smtp);
        verify(store,never()).finishSending(any(),any());
        assertThat(output.getOut()).contains("stage=SENDING_COMMIT").doesNotContain("PRIVATE_SQL_PAYLOAD");
    }

    @Test void lostClaimBeforeSendingDoesNotSend() {
        when(store.startSending(claim,email)).thenReturn(false);
        worker.runOnce(); verifyNoInteractions(smtp);
    }

    @Test void databaseFailureAfterAckNeverBecomesImmediateResendOrSafeRetry(CapturedOutput output) {
        when(store.finishSending(claim,SmtpResult.ACCEPTED)).thenThrow(new DataAccessResourceFailureException("PRIVATE_RECIPIENT"));
        worker.runOnce();
        verify(smtp,times(1)).send(claim,email);
        verify(store,never()).finishSending(claim,SmtpResult.RETRY);
        verify(store,never()).finishPreparation(any(),any(),any());
        assertThat(output.getOut()).contains("stage=RESULT_COMMIT").doesNotContain("PRIVATE_RECIPIENT");
    }

    @Test void genericSenderFailureIsUnknownRatherThanProofOfNonAcceptance() {
        when(smtp.send(claim,email)).thenThrow(new IllegalStateException("opaque failure"));
        worker.runOnce(); verify(store).finishSending(claim,SmtpResult.UNKNOWN);
    }

    @Test void preparedSnapshotBypassesAuthAndRenderingEntirely() {
        var prepared=new DeliveryClaim(claim.notificationId(),claim.lockToken(),claim.userId(),claim.templateCode(),
                1,claim.payload(),claim.occurredAt(),claim.messageId(),2,email,claim.destinationId(),claim.originalOccurredAt());
        when(store.claim()).thenReturn(Optional.of(prepared));
        when(store.startSending(prepared,email)).thenReturn(true);
        when(smtp.send(prepared,email)).thenReturn(SmtpResult.ACCEPTED);
        worker.runOnce(); verifyNoInteractions(contacts,templates); verify(smtp).send(prepared,email);
    }

    @Test void invalidTemplateFailsBeforeSending() {
        when(templates.render(anyString(),any(),anyString())).thenThrow(new IllegalArgumentException("invalid"));
        worker.runOnce();
        verify(store).finishPreparation(claim,JdbcNotificationDeliveryStore.PreparationResult.FAILED,"TEMPLATE_INVALID");
        verifyNoInteractions(smtp); verify(store,never()).startSending(any(),any());
    }

    @Test void unexpectedContactFailureRemainsPreparationLeaseForSafeRecovery() {
        when(contacts.resolve(any())).thenThrow(new IllegalStateException("AUTH_CONTACT_INTERRUPTED"));
        worker.runOnce(); verifyNoInteractions(smtp); verify(store,never()).startSending(any(),any());
    }

    @Test void interruptBeforeClaimNeverDoesWork() {
        Thread.currentThread().interrupt(); worker.runOnce(); verifyNoInteractions(store,contacts,templates,smtp);
    }

    @Test void interruptAfterSendingCommitPreventsSmtpAndLeavesConservativeRecovery() {
        when(store.startSending(claim,email)).thenAnswer(invocation -> { Thread.currentThread().interrupt(); return true; });
        worker.runOnce(); verifyNoInteractions(smtp); verify(store,never()).finishSending(any(),any());
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    @Test void ambientTransactionRejectedBeforeClaim() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try { assertThatThrownBy(worker::runOnce).isInstanceOf(IllegalStateException.class); }
        finally { TransactionSynchronizationManager.clear(); }
        verifyNoInteractions(store,contacts,templates,smtp);
    }

    @Test void sameInstanceCannotOverlapAndShutdownDuringPreparationPreventsSend() throws Exception {
        var entered=new CountDownLatch(1); var release=new CountDownLatch(1);
        when(contacts.resolve(any())).thenAnswer(invocation -> {
            entered.countDown(); assertThat(release.await(3,TimeUnit.SECONDS)).isTrue();
            return new ContactResolution(ContactResolution.Outcome.AVAILABLE,claim.userId(),email.recipient(),"CONTACT_AVAILABLE");
        });
        var first=CompletableFuture.runAsync(worker::runOnce);
        try {
            assertThat(entered.await(3,TimeUnit.SECONDS)).isTrue();
            worker.runOnce(); verify(store,times(1)).claim(); worker.stop();
        } finally { release.countDown(); }
        first.get(3,TimeUnit.SECONDS);
        worker.runOnce(); verify(store,times(1)).claim(); verifyNoInteractions(smtp);
    }
}
