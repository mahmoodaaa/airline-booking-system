package com.project.paymentservice.gateway;

import com.project.paymentservice.gateway.exception.GatewayAmbiguousException;
import com.project.paymentservice.gateway.exception.GatewayDefinitiveException;
import com.project.paymentservice.gateway.model.CheckoutRequest;
import com.project.paymentservice.gateway.model.CheckoutResult;
import com.project.paymentservice.gateway.model.RefundResult;
import java.util.Optional;

import com.project.paymentservice.enums.PaymentProvider;

/**
 * Provider-neutral payment gateway abstraction.
 *
 * createCheckout has three outcomes:
 *
 * SUCCESS
 * → returns CheckoutResult
 *
 * DEFINITIVE FAILURE
 * → GatewayDefinitiveException
 *
 * AMBIGUOUS OUTCOME
 * → GatewayAmbiguousException
 *
 * Refund creation returns a provider observation: succeeded, unresolved, or failed.
 * Request errors retain the definitive/ambiguous exception distinction.
 *
 * Provider network calls must run outside DB transactions.
 */
public interface PaymentGateway {

    /**
     * Returns the provider this gateway handles.
     * Used by {@link PaymentGatewayResolver} to route requests.
     */
    PaymentProvider provider();

    /**
     * Creates a provider checkout/payment session.
     *
     * @param request provider-neutral checkout request
     * @return successful checkout result with redirect URL and provider identifiers
     * @throws GatewayDefinitiveException when the provider definitively rejects the request
     * @throws GatewayAmbiguousException  when the provider outcome is unknown
     *                                    (timeout, connection reset, lost response)
     */
    CheckoutResult createCheckout(CheckoutRequest request);


    /**
     * Issues a full refund for a previously captured payment.
     *
     * Creation is authorized only by the first refund claim. Keep a stable
     * idempotency key; later claims read existing provider state using findRefund.
     *
     * @param providerPaymentId provider's PaymentIntent / charge identifier
     * @param idempotencyKey    stable deterministic key; never regenerated across retries
     * @return provider reference and observed outcome; object creation alone is not success
     * @throws GatewayDefinitiveException when the provider definitively rejects the refund
     * @throws GatewayAmbiguousException  when the outcome is unknown
     */
    RefundResult refundFullPayment(String providerPaymentId, String idempotencyKey);

    /** Reads an existing refund. A missing result never authorizes another creation request. */
    Optional<RefundResult> findRefund(
            String providerPaymentId, String providerRefundId, String idempotencyKey);

}

