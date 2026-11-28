package com.project.paymentservice.service.impl;

import com.project.paymentservice.entity.Payment;
import com.project.paymentservice.entity.PaymentAttempt;
import com.project.paymentservice.enums.PaymentProvider;
import com.project.paymentservice.gateway.PaymentGateway;
import com.project.paymentservice.gateway.PaymentGatewayResolver;
import com.project.paymentservice.gateway.exception.GatewayAmbiguousException;
import com.project.paymentservice.gateway.exception.GatewayDefinitiveException;
import com.project.paymentservice.gateway.model.RefundResult;
import com.project.paymentservice.gateway.model.RefundResult.Outcome;
import com.project.paymentservice.repository.PaymentAttemptRepository;
import com.project.paymentservice.service.PaymentTransactionService;
import com.project.paymentservice.service.model.RefundClaim;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BookingRejectedRefundServiceTest {
    @Mock PaymentTransactionService transactions;
    @Mock PaymentAttemptRepository attempts;
    @Mock PaymentGatewayResolver resolver;
    @Mock PaymentGateway gateway;
    private BookingRejectedRefundService service;
    private Payment payment;
    private PaymentAttempt attempt;

    @BeforeEach void setUp() {
        service = new BookingRejectedRefundService(transactions, attempts, resolver);
        payment = Payment.builder().id(UUID.randomUUID()).succeededAttemptId(UUID.randomUUID()).build();
        attempt = PaymentAttempt.builder().id(payment.getSucceededAttemptId()).provider(PaymentProvider.STRIPE)
                .providerPaymentId("pi_payment").build();
    }
    private void claim(boolean create) {
        when(transactions.claimRejectedBookingRefund(payment.getId())).thenReturn(Optional.of(new RefundClaim(payment, create)));
        when(attempts.findById(attempt.getId())).thenReturn(Optional.of(attempt));
        when(resolver.resolve(PaymentProvider.STRIPE)).thenReturn(gateway);
    }
    private String key() { return "booking-rejected-refund:" + payment.getId(); }

    @Test void successClaimsThenSendsThenRetainsReferenceThenFinalizes() {
        claim(true);
        when(gateway.refundFullPayment("pi_payment", key())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return new RefundResult("re_one", Outcome.SUCCEEDED);
        });
        service.refund(payment.getId());
        var order = inOrder(transactions, gateway);
        order.verify(transactions).claimRejectedBookingRefund(payment.getId());
        order.verify(gateway).refundFullPayment("pi_payment", key());
        order.verify(transactions).recordRefundReference(payment.getId(), "re_one");
        order.verify(transactions).markRefundSucceeded(payment.getId(), "re_one");
    }
    @Test void completedReplayDoesNotCallStripeAgain() {
        when(transactions.claimRejectedBookingRefund(payment.getId())).thenReturn(Optional.empty());
        service.refund(payment.getId()); verifyNoInteractions(gateway, attempts, resolver);
    }
    @Test void pendingReferenceIsSavedBeforeUnknownAndRetryReadsOnly() {
        claim(false); payment.setProviderRefundId("re_one");
        when(gateway.findRefund("pi_payment", "re_one", key())).thenReturn(Optional.of(new RefundResult("re_one", Outcome.UNRESOLVED)));
        assertThatThrownBy(() -> service.refund(payment.getId())).isInstanceOf(GatewayAmbiguousException.class);
        var order = inOrder(transactions);
        order.verify(transactions).claimRejectedBookingRefund(payment.getId());
        order.verify(transactions).recordRefundReference(payment.getId(), "re_one");
        order.verify(transactions).markRefundUnknown(eq(payment.getId()), anyString());
        verify(gateway, never()).refundFullPayment(any(), any());
        verify(transactions, never()).markRefundSucceeded(any(), any());
        verify(transactions, never()).markRefundFailed(any(), any());
    }
    @Test void laterDefinitiveSuccessUsesExistingReference() {
        claim(false); payment.setProviderRefundId("re_one");
        when(gateway.findRefund("pi_payment", "re_one", key())).thenReturn(Optional.of(new RefundResult("re_one", Outcome.SUCCEEDED)));
        service.refund(payment.getId());
        verify(transactions).markRefundSucceeded(payment.getId(), "re_one");
        verify(gateway, never()).refundFullPayment(any(), any());
    }
    @Test void unknownWithoutReferenceCannotBlindlyCreateAnotherRefund() {
        claim(false);
        when(gateway.findRefund("pi_payment", null, key())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.refund(payment.getId())).isInstanceOf(GatewayAmbiguousException.class);
        verify(transactions).markRefundUnknown(eq(payment.getId()), anyString());
        verify(gateway, never()).refundFullPayment(any(), any());
    }
    @Test void providerTimeoutStaysUnknown() {
        claim(true); when(gateway.refundFullPayment("pi_payment", key())).thenThrow(new GatewayAmbiguousException("timeout"));
        assertThatThrownBy(() -> service.refund(payment.getId())).isInstanceOf(GatewayAmbiguousException.class);
        verify(transactions).markRefundUnknown(payment.getId(), "timeout");
        verify(transactions, never()).markRefundFailed(any(), any());
    }
    @Test void definitiveRejectionDoesNotCreateSuccess() {
        claim(true); when(gateway.refundFullPayment("pi_payment", key())).thenThrow(new GatewayDefinitiveException("rejected"));
        service.refund(payment.getId());
        verify(transactions).markRefundFailed(payment.getId(), "rejected");
        verify(transactions, never()).markRefundSucceeded(any(), any());
    }
    @Test void verifiedFailedRefundStillRetainsReference() {
        claim(true); when(gateway.refundFullPayment("pi_payment", key())).thenReturn(new RefundResult("re_one", Outcome.FAILED));
        service.refund(payment.getId());
        var order = inOrder(transactions);
        order.verify(transactions).claimRejectedBookingRefund(payment.getId());
        order.verify(transactions).recordRefundReference(payment.getId(), "re_one");
        order.verify(transactions).markRefundFailed(eq(payment.getId()), anyString());
    }
    @Test void dbFailureAfterVerifiedSuccessIsNotProviderFailureAndDoesNotResend() {
        claim(true); when(gateway.refundFullPayment("pi_payment", key())).thenReturn(new RefundResult("re_one", Outcome.SUCCEEDED));
        when(transactions.markRefundSucceeded(payment.getId(), "re_one")).thenThrow(new DataAccessResourceFailureException("db"));
        assertThatThrownBy(() -> service.refund(payment.getId())).isInstanceOf(DataAccessResourceFailureException.class);
        verify(gateway, times(1)).refundFullPayment("pi_payment", key());
        verify(transactions).recordRefundReference(payment.getId(), "re_one");
        verify(transactions, never()).markRefundFailed(any(), any());
        verify(transactions, never()).markRefundUnknown(any(), any());
    }
    @Test void referencePersistenceFailureCannotBeClassifiedAsProviderFailure() {
        claim(true); when(gateway.refundFullPayment("pi_payment", key())).thenReturn(new RefundResult("re_one", Outcome.UNRESOLVED));
        doThrow(new DataAccessResourceFailureException("db")).when(transactions).recordRefundReference(payment.getId(), "re_one");
        assertThatThrownBy(() -> service.refund(payment.getId())).isInstanceOf(DataAccessResourceFailureException.class);
        verify(transactions, never()).markRefundUnknown(any(), any()); verify(transactions, never()).markRefundFailed(any(), any());
    }
    @Test void rejectsAmbientTransactionBeforeClaimOrNetwork() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> service.refund(payment.getId())).isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(transactions, attempts, gateway);
        } finally { TransactionSynchronizationManager.setActualTransactionActive(false); }
    }
}
