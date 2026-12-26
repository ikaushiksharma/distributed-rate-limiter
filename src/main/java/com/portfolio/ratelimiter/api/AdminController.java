package com.portfolio.ratelimiter.api;

import com.portfolio.ratelimiter.policy.PolicyProperties;
import com.portfolio.ratelimiter.policy.PolicyResolver;
import com.portfolio.ratelimiter.policy.RateLimitPolicy;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Operational surface for the limiter itself.
 *
 * <p>Excluded from rate limiting (see {@code EXCLUDED_PATHS}) so an operator can always reach it —
 * including during the incident where every other endpoint is throttling. In a real deployment this
 * would sit behind an admin authentication filter and a separate management port.
 */
@RestController
@RequestMapping("/admin/policies")
public class AdminController {

    private final PolicyResolver resolver;
    private final PolicyProperties properties;

    public AdminController(PolicyResolver resolver, PolicyProperties properties) {
        this.resolver = resolver;
        this.properties = properties;
    }

    /** Answers "which rule would actually apply to this call?" without having to send the call. */
    @GetMapping("/resolve")
    public RateLimitPolicy resolve(
            @RequestParam(required = false) String tenantId,
            @RequestParam(defaultValue = "GET") String method,
            @RequestParam String path) {
        return resolver.resolve(tenantId, method.toUpperCase(), path);
    }

    /** Hot-reload a tenant override. The resolver swaps its immutable snapshot atomically. */
    @PostMapping("/tenant-override")
    public synchronized ResponseEntity<Map<String, Object>> upsertTenantOverride(
            @RequestParam String tenantId,
            @Valid @RequestBody PolicyProperties.Rule rule) {
        // Build the policy first. Storing a rule that cannot become one would make this and every
        // later reload fail.
        RateLimitPolicy policy;
        try {
            policy = rule.toPolicy("tenant_" + tenantId);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        properties.getTenantOverrides().put(tenantId, rule);
        resolver.reload(properties);
        return ResponseEntity.ok(Map.of(
                "tenantId", tenantId,
                "applied", policy));
    }

    @GetMapping
    public PolicyProperties current() {
        return properties;
    }
}
