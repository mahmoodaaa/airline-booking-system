package com.project.paymentservice.controller;

import com.project.paymentservice.service.StripeWebhookService;
import com.project.paymentservice.webhook.stripe.StripeWebhookInProgressException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/api/webhooks")
@RequiredArgsConstructor
public class StripeWebhookController {

    private final StripeWebhookService stripeWebhookService;

    @PostMapping("/stripe")
    public ResponseEntity<Void> handleStripeWebhook(@RequestBody byte[] rawBody,
            @RequestHeader(value = "Stripe-Signature", required = false) String signatureHeader) {

        stripeWebhookService.processWebhook(rawBody, signatureHeader);

        return ResponseEntity.ok().build();
    }

    @ExceptionHandler(StripeWebhookInProgressException.class)
    public ResponseEntity<Map<String, String>> handleInProgress(StripeWebhookInProgressException exception) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("message", exception.getMessage()));
    }
}
