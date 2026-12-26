package com.portfolio.ratelimiter.web;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

/**
 * Decides <em>who</em> is being limited.
 *
 * <p>Order matters and is a security consideration, not just a preference:
 * <ol>
 *   <li>Authenticated tenant/API key — the strongest identity, cannot be spoofed once validated.
 *   <li>Client IP — the fallback for anonymous traffic.
 * </ol>
 *
 * <p>{@code X-Forwarded-For} is only trusted when the deployment sits behind a proxy that
 * overwrites it, because the header is caller-controlled and trivially forged. An attacker who can
 * set it at will can mint a fresh identity per request and bypass IP limiting entirely. The
 * {@code trustProxyHeaders} flag makes that trust boundary explicit and off by default.
 */
@Component
public class IdentityResolver {

    static final String TENANT_HEADER = "X-Tenant-Id";
    static final String API_KEY_HEADER = "X-API-Key";
    private static final String FORWARDED_FOR = "X-Forwarded-For";

    private final boolean trustProxyHeaders;

    public IdentityResolver(
            @org.springframework.beans.factory.annotation.Value("${ratelimit.trust-proxy-headers:false}")
            boolean trustProxyHeaders) {
        this.trustProxyHeaders = trustProxyHeaders;
    }

    public Identity resolve(HttpServletRequest request) {
        String tenant = request.getHeader(TENANT_HEADER);
        if (tenant != null && !tenant.isBlank()) {
            // Prefixed like the other kinds: otherwise a tenant header of "ip:10.0.0.1" would share,
            // and could drain, the bucket of the anonymous client at that address.
            return new Identity("tenant:" + tenant.trim(), tenant.trim(), IdentityType.TENANT);
        }

        String apiKey = request.getHeader(API_KEY_HEADER);
        if (apiKey != null && !apiKey.isBlank()) {
            // Hash the key so it never reaches Redis, logs, or a heap dump in plaintext.
            return new Identity("key:" + sha256Short(apiKey), null, IdentityType.API_KEY);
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

    private static String sha256Short(String value) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public enum IdentityType { TENANT, API_KEY, IP }

    /**
     * @param key      the value used to build the Redis bucket key
     * @param tenantId the tenant id when known, for looking up per-tenant policy overrides
     */
    public record Identity(String key, String tenantId, IdentityType type) {
    }
}
