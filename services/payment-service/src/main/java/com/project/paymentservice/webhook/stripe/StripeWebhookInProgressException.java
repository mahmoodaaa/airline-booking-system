package com.project.paymentservice.webhook.stripe;

/** The existing inbox owner is still processing; this delivery must be retried. */
public final class StripeWebhookInProgressException extends RuntimeException {
    public StripeWebhookInProgressException() {
        super("Webhook processing is in progress. Please retry.");
    }
}
