package com.stripe.sample.controller;

import com.stripe.sample.service.CheckoutReturnService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@ConditionalOnProperty(name = "sample.checkout.return-enabled", havingValue = "true")
public class CheckoutReturnController {
    private final CheckoutReturnService service;

    public CheckoutReturnController(CheckoutReturnService service) {
        this.service = service;
    }

    @PostMapping("/checkout/orders/{orderId}/return")
    public ResponseEntity<?> fulfill(@PathVariable UUID orderId,
            @RequestHeader("X-Checkout-Return-Token") String token) {
        try {
            return ResponseEntity.ok(Map.of("outcome", service.fulfill(orderId, token).name()));
        } catch (SecurityException rejected) {
            return ResponseEntity.status(403).body(Map.of("error", "Invalid checkout return authorization"));
        }
    }
}
