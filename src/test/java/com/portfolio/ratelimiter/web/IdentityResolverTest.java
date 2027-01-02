package com.portfolio.ratelimiter.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.policy.PolicyProperties;
import java.util.Map;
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

    private static IdentityResolver resolver(boolean trustProxyHeaders, boolean trustTenantHeader) {
        var properties = new PolicyProperties();
        // SHA-256 of "acme-key"
        properties.setApiKeys(Map.of("afacab3575137afa4e00d9cbcafcb14c9ae25f779d964eb0ea5b2c4eb5dfd163", "acme"));
        return new IdentityResolver(trustProxyHeaders, trustTenantHeader, properties);
    }

    @Test
    @DisplayName("X-Tenant-Id is IGNORED by default — otherwise anyone could claim the biggest plan")
    void ignoresTenantHeaderByDefault() {
        var req = request();
        req.addHeader("X-Tenant-Id", "enterprise-acme");

        var identity = resolver(false, false).resolve(req);

        assertThat(identity.key()).isEqualTo("ip:10.0.0.1");
        assertThat(identity.tenantId()).as("no tenant, so no tenant override").isNull();
    }

    @Test
    @DisplayName("X-Tenant-Id is used when a gateway is trusted to set it")
    void usesTenantHeaderWhenTrusted() {
        var req = request();
        req.addHeader("X-Tenant-Id", "beta");
        req.addHeader("X-API-Key", "acme-key");

        var identity = resolver(false, true).resolve(req);

        assertThat(identity.type()).isEqualTo(IdentityResolver.IdentityType.TENANT);
        assertThat(identity.key()).isEqualTo("tenant:beta");
        assertThat(identity.tenantId()).isEqualTo("beta");
    }

    @Test
    @DisplayName("a tenant name cannot be crafted to land in an anonymous client's bucket")
    void tenantCannotImpersonateAnIpBucket() {
        var resolver = resolver(false, true);
        var attacker = request();
        attacker.addHeader("X-Tenant-Id", "ip:10.0.0.1");

        assertThat(resolver.resolve(attacker).key()).isNotEqualTo(resolver.resolve(request()).key());
    }

    @Test
    @DisplayName("a known API key identifies its tenant, and the key itself goes nowhere")
    void knownApiKeyResolvesToTenant() {
        var req = request();
        req.addHeader("X-API-Key", "acme-key");

        var identity = resolver(false, false).resolve(req);

        assertThat(identity.tenantId()).isEqualTo("acme");
        assertThat(identity.key()).isEqualTo("tenant:acme");
    }

    @Test
    @DisplayName("an unknown API key is limited by IP — a made-up key per request buys nothing")
    void unknownApiKeyFallsBackToIp() {
        var resolver = resolver(false, false);

        for (String key : new String[] {"made-up-1", "made-up-2", ""}) {
            var req = request();
            req.addHeader("X-API-Key", key);
            assertThat(resolver.resolve(req).key()).isEqualTo("ip:10.0.0.1");
        }
    }

    @Test
    @DisplayName("anonymous traffic falls back to the socket address")
    void fallsBackToRemoteAddress() {
        var identity = resolver(false, false).resolve(request());

        assertThat(identity.type()).isEqualTo(IdentityResolver.IdentityType.IP);
        assertThat(identity.key()).isEqualTo("ip:10.0.0.1");
    }

    @Test
    @DisplayName("X-Forwarded-For is IGNORED by default — otherwise the limiter is trivially bypassed")
    void ignoresForwardedForWhenProxyNotTrusted() {
        var req = request();
        req.addHeader("X-Forwarded-For", "1.2.3.4");

        var identity = resolver(false, false).resolve(req);

        assertThat(identity.key())
                .as("an attacker forging XFF could otherwise mint a new identity per request")
                .isEqualTo("ip:10.0.0.1");
    }

    @Test
    @DisplayName("X-Forwarded-For is honoured when explicitly trusted, using the left-most hop")
    void usesForwardedForWhenProxyTrusted() {
        var req = request();
        req.addHeader("X-Forwarded-For", "1.2.3.4, 10.0.0.5, 10.0.0.6");

        var identity = resolver(true, false).resolve(req);

        assertThat(identity.key())
                .as("left-most entry is the original client; the rest are proxy hops")
                .isEqualTo("ip:1.2.3.4");
    }

    @Test
    @DisplayName("blank headers are treated as absent rather than as a shared empty identity")
    void blankHeadersAreIgnored() {
        var req = request();
        req.addHeader("X-Tenant-Id", "   ");

        var identity = resolver(false, true).resolve(req);

        assertThat(identity.type())
                .as("a blank tenant must not collapse all callers into one bucket")
                .isEqualTo(IdentityResolver.IdentityType.IP);
    }
}
