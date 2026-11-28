package com.project.paymentservice.gateway.stripe;

import com.project.paymentservice.config.StripeProperties;
import com.project.paymentservice.gateway.exception.GatewayAmbiguousException;
import com.project.paymentservice.gateway.exception.GatewayDefinitiveException;
import com.project.paymentservice.gateway.model.RefundResult.Outcome;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.model.Refund;
import com.stripe.model.StripeCollection;
import com.stripe.net.RequestOptions;
import com.stripe.param.RefundCreateParams;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class StripeRefundGatewayTest {
    @Mock StripeRefundClient client;
    private StripePaymentGateway gateway;
    private static final String KEY = "booking-rejected-refund:payment";

    @BeforeEach void setUp() {
        gateway = new StripePaymentGateway(mock(StripeCheckoutClient.class), client,
                new StripeProperties(), new StripeAmountConverter());
    }
    @Test void creationVerifiesSuccessAndPreservesProviderIdempotencyAndCorrelation() throws Exception {
        when(client.createRefund(any(), any())).thenReturn(refund("succeeded"));
        var result = gateway.refundFullPayment("pi_payment", KEY);
        assertThat(result.providerRefundId()).isEqualTo("re_one");
        assertThat(result.outcome()).isEqualTo(Outcome.SUCCEEDED);
        var params = ArgumentCaptor.forClass(RefundCreateParams.class);
        var options = ArgumentCaptor.forClass(RequestOptions.class);
        verify(client).createRefund(params.capture(), options.capture());
        assertThat(params.getValue().getPaymentIntent()).isEqualTo("pi_payment");
        assertThat(params.getValue().getAmount()).isNull();
        assertThat(params.getValue().getMetadata()).isEqualTo(Map.of("technical_refund_key", KEY));
        assertThat(options.getValue().getIdempotencyKey()).isEqualTo(KEY);
    }
    @ParameterizedTest @ValueSource(strings = {"pending", "requires_action", "unexpected_future_status"})
    void unresolvedStatusRetainsReferenceWithoutDeclaringFailure(String status) throws Exception {
        when(client.createRefund(any(), any())).thenReturn(refund(status));
        var result = gateway.refundFullPayment("pi_payment", KEY);
        assertThat(result.outcome()).isEqualTo(Outcome.UNRESOLVED);
        assertThat(result.providerRefundId()).isEqualTo("re_one");
    }
    @Test void nullStatusIsUnresolvedAndStillRetainsReference() throws Exception {
        when(client.createRefund(any(), any())).thenReturn(refund(null));
        assertThat(gateway.refundFullPayment("pi_payment", KEY).outcome()).isEqualTo(Outcome.UNRESOLVED);
    }
    @ParameterizedTest @ValueSource(strings = {"failed", "canceled"})
    void definitiveProviderStatusIsFailed(String status) throws Exception {
        when(client.createRefund(any(), any())).thenReturn(refund(status));
        assertThat(gateway.refundFullPayment("pi_payment", KEY).outcome()).isEqualTo(Outcome.FAILED);
    }
    @Test void readsCurrentRefundInsteadOfCachedCreationResponse() throws Exception {
        when(client.retrieveRefund("re_one")).thenReturn(refund("succeeded"));
        assertThat(gateway.findRefund("pi_payment", "re_one", KEY).orElseThrow().outcome()).isEqualTo(Outcome.SUCCEEDED);
        verify(client, never()).createRefund(any(), any());
        verify(client, never()).listRefunds(any());
    }
    @Test void lostCreationResponseCanBeRecoveredThroughCorrelatedRead() throws Exception {
        collection(List.of(refund("pending")), false);
        assertThat(gateway.findRefund("pi_payment", null, KEY).orElseThrow().outcome()).isEqualTo(Outcome.UNRESOLVED);
        verify(client, never()).createRefund(any(), any());
    }
    @Test void missingRefundDoesNotAuthorizeCreation() throws Exception {
        collection(List.of(), false);
        assertThat(gateway.findRefund("pi_payment", null, KEY)).isEmpty();
        verify(client, never()).createRefund(any(), any());
    }
    @Test void uncorrelatedRefundRequiresReview() throws Exception {
        var refund = refund("succeeded"); refund.setMetadata(Map.of()); collection(List.of(refund), false);
        assertThatThrownBy(() -> gateway.findRefund("pi_payment", null, KEY)).isInstanceOf(GatewayAmbiguousException.class);
    }
    @Test void multipleRefundsAreNotGuessed() throws Exception {
        collection(List.of(refund("succeeded"), refund("pending")), false);
        assertThatThrownBy(() -> gateway.findRefund("pi_payment", null, KEY)).isInstanceOf(GatewayAmbiguousException.class);
    }
    @Test void truncatedProviderListCannotEstablishUniqueIdentity() throws Exception {
        collection(List.of(refund("succeeded")), true);
        assertThatThrownBy(() -> gateway.findRefund("pi_payment", null, KEY)).isInstanceOf(GatewayAmbiguousException.class);
    }
    @Test void wrongPaymentIntentCannotFinalizeRefund() throws Exception {
        var refund = refund("succeeded"); refund.setPaymentIntent("pi_other");
        when(client.retrieveRefund("re_one")).thenReturn(refund);
        assertThatThrownBy(() -> gateway.findRefund("pi_payment", "re_one", KEY)).isInstanceOf(GatewayAmbiguousException.class);
    }
    @Test void failedRetrievalIsNotProofOfFailedRefund() throws Exception {
        when(client.retrieveRefund("re_one")).thenThrow(mock(InvalidRequestException.class));
        assertThatThrownBy(() -> gateway.findRefund("pi_payment", "re_one", KEY)).isInstanceOf(GatewayAmbiguousException.class);
    }
    @Test void creationTimeoutStaysAmbiguous() throws Exception {
        when(client.createRefund(any(), any())).thenThrow(mock(ApiConnectionException.class));
        assertThatThrownBy(() -> gateway.refundFullPayment("pi_payment", KEY)).isInstanceOf(GatewayAmbiguousException.class);
    }
    @Test void definitiveCreationRejectionRemainsDefinitive() throws Exception {
        when(client.createRefund(any(), any())).thenThrow(mock(InvalidRequestException.class));
        assertThatThrownBy(() -> gateway.refundFullPayment("pi_payment", KEY)).isInstanceOf(GatewayDefinitiveException.class);
    }
    private Refund refund(String status) {
        Refund refund = new Refund(); refund.setId("re_one"); refund.setPaymentIntent("pi_payment");
        refund.setStatus(status); refund.setMetadata(Map.of("technical_refund_key", KEY)); return refund;
    }
    private void collection(List<Refund> data, boolean more) throws Exception {
        StripeCollection<Refund> list = new StripeCollection<>(); list.setData(data); list.setHasMore(more);
        when(client.listRefunds("pi_payment")).thenReturn(list);
    }
}
