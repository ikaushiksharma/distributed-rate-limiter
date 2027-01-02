package com.portfolio.ratelimiter.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

/**
 * End-to-end HTTP contract tests against a real embedded server and a real Redis.
 *
 * <p>These assert the things a client integrator actually depends on: the status code, the
 * {@code Retry-After} header, the {@code X-RateLimit-*} headers, and the shape of the error body.
 * The unit tests prove the algorithm is right; these prove the algorithm is correctly <em>exposed</em>.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "ratelimit.trust-tenant-header=true")   // these tests play the gateway
class RateLimitFilterIntegrationTest extends RedisTestBase {

    @Autowired
    private TestRestTemplate rest;

    @LocalServerPort
    private int port;

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private HttpEntity<String> asTenant(String tenantId) {
        var headers = new HttpHeaders();
        headers.set("X-Tenant-Id", tenantId);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>("{}", headers);
    }

    @Test
    @DisplayName("every response carries the X-RateLimit-* headers, not just rejections")
    void exposesRateLimitHeadersOnSuccess() {
        var response = rest.exchange(url("/api/search"), HttpMethod.GET,
                asTenant("tenant-" + UUID.randomUUID()), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-RateLimit-Limit")).isEqualTo("60");
        assertThat(response.getHeaders().getFirst("X-RateLimit-Remaining")).isEqualTo("59");
        assertThat(response.getHeaders().getFirst("X-RateLimit-Reset")).isNotNull();
    }

    @Test
    @DisplayName("exceeding the limit yields 429 with Retry-After and an RFC 9457 problem body")
    void returns429WithRetryAfter() {
        var tenant = asTenant("tenant-" + UUID.randomUUID());

        // password_reset policy: 3 per 15 minutes.
        for (int i = 0; i < 3; i++) {
            var ok = rest.exchange(url("/api/auth/reset-password"), HttpMethod.POST, tenant, String.class);
            assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        var throttled = rest.exchange(url("/api/auth/reset-password"), HttpMethod.POST, tenant, String.class);

        assertThat(throttled.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(throttled.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))
                .as("clients need a concrete backoff hint")
                .isNotNull();
        assertThat(Integer.parseInt(throttled.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)))
                .as("Retry-After is in whole seconds and must never be 0")
                .isGreaterThan(0);
        assertThat(throttled.getHeaders().getContentType().toString())
                .contains("application/problem+json");
        assertThat(throttled.getBody())
                .contains("\"status\":429")
                .contains("Too Many Requests")
                .contains("retryAfterSeconds");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/auth/reset%2Dpassword",
            "/api/auth/reset-password;x=1"})
    @DisplayName("rewriting the URL cannot dodge the strict policy of the endpoint it reaches")
    void rawPathTricksCannotBypassPolicy(String rawPath) {
        var tenant = asTenant("tenant-" + UUID.randomUUID());

        var response = rest.exchange(URI.create(url(rawPath)), HttpMethod.POST, tenant, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-RateLimit-Limit")).isEqualTo("3");
    }

    @Test
    @DisplayName("an invalid tenant override is refused and does not break later updates")
    void invalidOverrideDoesNotPoisonConfiguration() {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        for (String bad : new String[] {"{\"limit\":0}", "{\"limit\":5,\"window\":\"PT0S\"}"}) {
            var refused = rest.postForEntity(url("/admin/policies/tenant-override?tenantId=bad"),
                    new HttpEntity<>(bad, headers), String.class);
            assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }

        var accepted = rest.postForEntity(url("/admin/policies/tenant-override?tenantId=good"),
                new HttpEntity<>("{\"limit\":5}", headers), String.class);
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("limits are scoped per tenant, so one noisy customer cannot throttle another")
    void limitsAreIsolatedPerTenant() {
        var noisy = asTenant("noisy-" + UUID.randomUUID());
        var quiet = asTenant("quiet-" + UUID.randomUUID());

        for (int i = 0; i < 4; i++) {
            rest.exchange(url("/api/auth/reset-password"), HttpMethod.POST, noisy, String.class);
        }

        var quietResponse = rest.exchange(url("/api/auth/reset-password"), HttpMethod.POST, quiet, String.class);
        assertThat(quietResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("the configured tenant override raises the ceiling for that tenant only")
    void tenantOverrideIsApplied() {
        var enterprise = asTenant("enterprise-acme");   // configured with limit 10000

        var response = rest.exchange(url("/api/search"), HttpMethod.GET, enterprise, String.class);

        assertThat(response.getHeaders().getFirst("X-RateLimit-Limit"))
                .as("override must beat the route rule's limit of 60")
                .isEqualTo("10000");
    }

    @Test
    @DisplayName("actuator endpoints are never throttled, so monitoring survives an incident")
    void actuatorIsExcludedFromLimiting() {
        for (int i = 0; i < 50; i++) {
            var response = rest.getForEntity(url("/actuator/health"), String.class);
            assertThat(response.getStatusCode())
                    .as("health probe #%d must not be rate limited", i)
                    .isEqualTo(HttpStatus.OK);
            assertThat(response.getHeaders().getFirst("X-RateLimit-Limit"))
                    .as("the filter should not even run for excluded paths")
                    .isNull();
        }
    }

    @Test
    @DisplayName("different routes draw from independent budgets")
    void routesHaveIndependentBudgets() {
        var tenant = asTenant("tenant-" + UUID.randomUUID());

        for (int i = 0; i < 4; i++) {
            rest.exchange(url("/api/auth/reset-password"), HttpMethod.POST, tenant, String.class);
        }

        var search = rest.exchange(url("/api/search"), HttpMethod.GET, tenant, String.class);
        assertThat(search.getStatusCode())
                .as("exhausting the password-reset budget must not affect search")
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("anonymous callers fall back to IP-based limiting rather than sharing one bucket")
    void anonymousTrafficFallsBackToIp() {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        var anonymous = new HttpEntity<>("{}", headers);

        var response = rest.exchange(url("/api/search"), HttpMethod.GET, anonymous, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-RateLimit-Limit")).isEqualTo("60");
    }

    @Test
    @DisplayName("the admin resolve endpoint reports which policy would apply")
    void adminCanResolvePolicy() {
        var response = rest.getForEntity(
                url("/admin/policies/resolve?method=POST&path=/api/auth/reset-password"), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody())
                .contains("password_reset")
                .contains("SLIDING_WINDOW");
    }
}
