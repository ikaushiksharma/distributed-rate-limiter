package com.portfolio.ratelimiter.web;

import com.portfolio.ratelimiter.policy.PolicyProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Decides <em>who</em> is being limited.
 *
 * <p>Every header is written by the caller, so none of them proves anything by itself. A client that
 * is believed without proof can pick a tenant with a higher limit, or a new identity per request and
 * never be limited at all. So:
 * <ol>
 *   <li>{@code X-Tenant-Id} counts only with {@code trust-tenant-header}, for a deployment behind a
 *       gateway that authenticates the caller and overwrites the header.
 *   <li>{@code X-API-Key} counts only when its hash is listed in {@code api-keys}.
 *   <li>Everyone else is limited by client IP. {@code X-Forwarded-For} is used for that only with
 *       {@code trust-proxy-headers}, behind a proxy that overwrites it.
 * </ol>
 */
@Component
public class IdentityResolver {

    static final String TENANT_HEADER = "X-Tenant-Id";
    static final String API_KEY_HEADER = "X-API-Key";
    private static final String FORWARDED_FOR = "X-Forwarded-For";

    private final boolean trustProxyHeaders;
    private final boolean trustTenantHeader;
    private final Map<String, String> tenantsByKeyHash;

    public IdentityResolver(
            @Value("${ratelimit.trust-proxy-headers:false}") boolean trustProxyHeaders,
            @Value("${ratelimit.trust-tenant-header:false}") boolean trustTenantHeader,
            PolicyProperties properties) {
        this.trustProxyHeaders = trustProxyHeaders;
        this.trustTenantHeader = trustTenantHeader;
        this.tenantsByKeyHash = Map.copyOf(properties.getApiKeys());
    }

    public Identity resolve(HttpServletRequest request) {
        String tenant = trustTenantHeader ? request.getHeader(TENANT_HEADER) : null;
        if (tenant == null || tenant.isBlank()) {
            String apiKey = request.getHeader(API_KEY_HEADER);
            tenant = apiKey == null ? null : tenantsByKeyHash.get(sha256(apiKey));
        }
        if (tenant != null && !tenant.isBlank()) {
            // Prefixed like the other kind: otherwise a tenant called "ip:10.0.0.1" would share,
            // and could drain, the bucket of the anonymous client at that address.
            return new Identity("tenant:" + tenant.trim(), tenant.trim(), IdentityType.TENANT);
        }

        return new Identity("ip:" + clientIp(request), null, IdentityType.IP);
    }

    private String clientIp(HttpServletRequest request) {
        if (trustProxyHeaders) {
            String forwarded = request.getHeader(FORWARDED_FOR);
            if (forwarded != null && !forwarded.isBlank()) {
                // Left-most entry is the original client; the rest are proxy hops.
                return forwarded.split(",")[0].trim();
            }
        }
        return request.getRemoteAddr();
    }

    private static String sha256(String value) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public enum IdentityType { TENANT, IP }

    /**
     * @param key      the value used to build the Redis bucket key
     * @param tenantId the tenant id when known, for looking up per-tenant policy overrides
     */
    public record Identity(String key, String tenantId, IdentityType type) {
    }
}
