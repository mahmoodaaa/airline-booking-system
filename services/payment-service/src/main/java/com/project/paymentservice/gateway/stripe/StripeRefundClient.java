package com.project.paymentservice.gateway.stripe;

import com.stripe.StripeClient;
import com.stripe.exception.StripeException;
import com.stripe.net.RequestOptions;
import com.stripe.param.RefundCreateParams;
import com.stripe.param.RefundListParams;
import com.stripe.model.Refund;
import com.stripe.model.StripeCollection;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Thin wrapper around the Stripe SDK for refund operations.
 * Exists purely to allow mocking in unit tests without deep-mocking
 * the StripeClient chain.
 */
@Component
@RequiredArgsConstructor
public class StripeRefundClient {

    private final StripeClient stripeClient;

    public Refund retrieveRefund(String refundId) throws StripeException {
        return stripeClient.v1().refunds().retrieve(refundId);
    }

    public StripeCollection<Refund> listRefunds(String paymentIntentId) throws StripeException {
        return stripeClient.v1().refunds().list(RefundListParams.builder()
                .setPaymentIntent(paymentIntentId).setLimit(2L).build());
    }

    public com.stripe.model.Refund createRefund(
            RefundCreateParams params,
            RequestOptions requestOptions) throws StripeException {

        return stripeClient
                .v1()
                .refunds()
                .create(params, requestOptions);
    }
}
