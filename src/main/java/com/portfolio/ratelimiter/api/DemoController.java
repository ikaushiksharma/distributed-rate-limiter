package com.portfolio.ratelimiter.api;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Stand-in for the protected upstream. Exists so the limiter can be exercised end-to-end and load
 * tested; in production the filter would sit in front of real handlers or a proxy route.
 */
@RestController
public class DemoController {

    @GetMapping("/api/search")
    public Map<String, Object> search() {
        return Map.of("results", java.util.List.of("alpha", "beta"), "cached", true);
    }

    @PostMapping("/api/orders")
    public Map<String, Object> createOrder() {
        return Map.of("orderId", java.util.UUID.randomUUID().toString(), "status", "ACCEPTED");
    }

    @PostMapping("/api/auth/reset-password")
    public Map<String, Object> resetPassword() {
        return Map.of("status", "EMAIL_SENT");
    }
}
