package com.project.paymentservice.gateway.model;

import java.util.Objects;

/** A provider observation, distinct from successful creation of a Refund object. */
public record RefundResult(String providerRefundId, Outcome outcome) {
    public enum Outcome { SUCCEEDED, UNRESOLVED, FAILED }

    public RefundResult {
        if (providerRefundId == null || providerRefundId.isBlank()) {
            throw new IllegalArgumentException("providerRefundId is required");
        }
        Objects.requireNonNull(outcome);
    }
}
