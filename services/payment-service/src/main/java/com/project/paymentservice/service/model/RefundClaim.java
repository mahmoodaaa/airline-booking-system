package com.project.paymentservice.service.model;

import com.project.paymentservice.entity.Payment;

/** Only the first NOT_STARTED claim authorizes a provider creation request. */
public record RefundClaim(Payment payment, boolean mayCreateRefund) {}
