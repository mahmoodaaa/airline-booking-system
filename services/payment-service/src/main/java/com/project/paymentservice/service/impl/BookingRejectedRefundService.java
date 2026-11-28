package com.project.paymentservice.service.impl;

import com.project.paymentservice.gateway.PaymentGatewayResolver;
import com.project.paymentservice.gateway.exception.GatewayAmbiguousException;
import com.project.paymentservice.gateway.exception.GatewayDefinitiveException;
import com.project.paymentservice.gateway.model.RefundResult;
import com.project.paymentservice.repository.PaymentAttemptRepository;
import com.project.paymentservice.service.PaymentTransactionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

/** Only the full technical refund for captured money and a definitively rejected Booking. */
@Service
@RequiredArgsConstructor
public class BookingRejectedRefundService {
    private final PaymentTransactionService transactionService;
    private final PaymentAttemptRepository attemptRepository;
    private final PaymentGatewayResolver gatewayResolver;

    public void refund(UUID paymentId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Refund orchestration cannot run inside a DB transaction");
        }
        var claimed = transactionService.claimRejectedBookingRefund(paymentId);
        if (claimed.isEmpty()) {
            return;
        }
        var claim = claimed.get();
        var payment = claim.payment();
        var attempt = attemptRepository.findById(payment.getSucceededAttemptId())
                .orElseThrow(() -> new IllegalStateException("Canonical successful attempt not found"));
        String providerPaymentId = attempt.getProviderPaymentId();
        if (providerPaymentId == null || providerPaymentId.isBlank()) {
            transactionService.markRefundFailed(paymentId, "Canonical attempt has no providerPaymentId; manual review required");
            return;
        }
        var gateway = gatewayResolver.resolve(attempt.getProvider());
        String idempotencyKey = "booking-rejected-refund:" + paymentId;
        final RefundResult result;
        try {
            if (claim.mayCreateRefund() && payment.getProviderRefundId() == null) {
                result = gateway.refundFullPayment(providerPaymentId, idempotencyKey);
            } else {
                result = gateway.findRefund(providerPaymentId, payment.getProviderRefundId(), idempotencyKey)
                        .orElseThrow(() -> new GatewayAmbiguousException(
                                "Previous refund outcome unresolved; no new refund authorized; financial review required"));
            }
        } catch (GatewayAmbiguousException ex) {
            transactionService.markRefundUnknown(paymentId, ex.getMessage());
            throw ex;
        } catch (GatewayDefinitiveException ex) {
            transactionService.markRefundFailed(paymentId, ex.getMessage());
            return;
        }
        // Retain the reference even if terminal outbox insertion later rolls back.
        // DB exceptions here must never be reclassified as provider rejection.
        transactionService.recordRefundReference(paymentId, result.providerRefundId());
        switch (result.outcome()) {
            case SUCCEEDED -> transactionService.markRefundSucceeded(paymentId, result.providerRefundId());
            case FAILED -> transactionService.markRefundFailed(paymentId, "Stripe verified refund failed or canceled");
            case UNRESOLVED -> {
                transactionService.markRefundUnknown(paymentId, "Stripe refund is not yet definitively resolved");
                throw new GatewayAmbiguousException("Stripe refund requires later verification");
            }
        }
    }
}