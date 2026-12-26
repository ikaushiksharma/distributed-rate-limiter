package com.portfolio.ratelimiter.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Identity resolution is a security boundary, so it gets security-flavoured tests: precedence,
 * secret handling, and spoofing resistance.
 */
class IdentityResolverTest {

    private static MockHttpServletRequest request() {
        var req = new MockHttpServletRequest();
        req.setRemoteAddr("10.0.0.1");
        return req;
    }

    @Test
    @DisplayName("an authenticated tenant outranks an API key and the IP")
    void tenantHeaderWins() {
        var req = request();
        req.addHeader("X-Tenant-Id", "acme");
        req.addHeader("X-API-Key", "secret-key");

        var identity = new IdentityResolver(false).resolve(req);

        assertThat(identity.type()).isEqualTo(IdentityResolver.IdentityType.TENANT);
        assertThat(identity.key()).isEqualTo("tenant:acme");
        assertThat(identity.tenantId()).isEqualTo("acme");
    }

    @Test
    @DisplayName("a tenant header cannot be crafted to land in an anonymous client's bucket")
    void tenantCannotImpersonateAnIpBucket() {
        var resolver = new IdentityResolver(false);
        var attacker = request();
        attacker.addHeader("X-Tenant-Id", "ip:10.0.0.1");

        assertThat(resolver.resolve(attacker).key()).isNotEqualTo(resolver.resolve(request()).key());
    }

    @Test
    @DisplayName("the API key is hashed, never stored or transmitted in plaintext")
    void apiKeyIsHashed() {
        var req = request();
        req.addHeader("X-API-Key", "super-secret-value");

        var identity = new IdentityResolver(false).resolve(req);

        assertThat(identity.type()).isEqualTo(IdentityResolver.IdentityType.API_KEY);
        assertThat(identity.key())
                .as("the raw key must never reach Redis or logs")
                .doesNotContain("super-secret-value")
                .startsWith("key:");
    }

    @Test
    @DisplayName("hashing is stable, so the same key always maps to the same bucket")
    void apiKeyHashIsDeterministic() {
        var resolver = new IdentityResolver(false);

        var first = request();
        first.addHeader("X-API-Key", "k1");
        var second = request();
        second.addHeader("X-API-Key", "k1");

        assertThat(resolver.resolve(first).key()).isEqualTo(resolver.resolve(second).key());
    }

    @Test
    @DisplayName("anonymous traffic falls back to the socket address")
    void fallsBackToRemoteAddress() {
        var identity = new IdentityResolver(false).resolve(request());

        assertThat(identity.type()).isEqualTo(IdentityResolver.IdentityType.IP);
        assertThat(identity.key()).isEqualTo("ip:10.0.0.1");
    }

    @Test
    @DisplayName("X-Forwarded-For is IGNORED by default — otherwise the limiter is trivially bypassed")
    void ignoresForwardedForWhenProxyNotTrusted() {
        var req = request();
        req.addHeader("X-Forwarded-For", "1.2.3.4");

        var identity = new IdentityResolver(false).resolve(req);

        assertThat(identity.key())
                .as("an attacker forging XFF could otherwise mint a new identity per request")
                .isEqualTo("ip:10.0.0.1");
    }

    @Test
    @DisplayName("X-Forwarded-For is honoured when explicitly trusted, using the left-most hop")
    void usesForwardedForWhenProxyTrusted() {
        var req = request();
        req.addHeader("X-Forwarded-For", "1.2.3.4, 10.0.0.5, 10.0.0.6");

        var identity = new IdentityResolver(true).resolve(req);

        assertThat(identity.key())
                .as("left-most entry is the original client; the rest are proxy hops")
                .isEqualTo("ip:1.2.3.4");
    }

    @Test
    @DisplayName("blank headers are treated as absent rather than as a shared empty identity")
    void blankHeadersAreIgnored() {
        var req = request();
        req.addHeader("X-Tenant-Id", "   ");

        var identity = new IdentityResolver(false).resolve(req);

        assertThat(identity.type())
                .as("a blank tenant must not collapse all callers into one bucket")
                .isEqualTo(IdentityResolver.IdentityType.IP);
    }
}
