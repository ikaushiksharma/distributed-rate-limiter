package com.portfolio.ratelimiter.policy;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.core.Algorithm;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Pure unit tests — no Spring context, no Redis. Precedence rules are logic, so test them as logic. */
class PolicyResolverTest {

    private static PolicyProperties.RouteRule route(
            String name, String pattern, String method, long limit) {
        var rule = new PolicyProperties.RouteRule();
        rule.setName(name);
        rule.setPattern(pattern);
        rule.setMethod(method);
        rule.setLimit(limit);
        rule.setWindow(Duration.ofMinutes(1));
        return rule;
    }

    private static PolicyProperties.Rule rule(long limit) {
        var r = new PolicyProperties.Rule();
        r.setLimit(limit);
        r.setWindow(Duration.ofMinutes(1));
        return r;
    }

    @Test
    @DisplayName("falls back to the default rule when nothing matches")
    void fallsBackToDefault() {
        var props = new PolicyProperties();
        props.setDefaultRule(rule(50));

        var resolved = new PolicyResolver(props).resolve(null, "GET", "/unmapped");

        assertThat(resolved.name()).isEqualTo("default");
        assertThat(resolved.limit()).isEqualTo(50);
    }

    @Test
    @DisplayName("a matching route rule beats the default")
    void routeBeatsDefault() {
        var props = new PolicyProperties();
        props.setDefaultRule(rule(50));
        props.setRoutes(java.util.List.of(route("search", "/api/search", "GET", 10)));

        var resolved = new PolicyResolver(props).resolve(null, "GET", "/api/search");

        assertThat(resolved.name()).isEqualTo("search");
        assertThat(resolved.limit()).isEqualTo(10);
    }

    @Test
    @DisplayName("route rules are method-sensitive")
    void routeRespectsHttpMethod() {
        var props = new PolicyProperties();
        props.setDefaultRule(rule(50));
        props.setRoutes(java.util.List.of(route("orders_write", "/api/orders", "POST", 5)));
        var resolver = new PolicyResolver(props);

        assertThat(resolver.resolve(null, "POST", "/api/orders").limit()).isEqualTo(5);
        assertThat(resolver.resolve(null, "GET", "/api/orders").limit())
                .as("a GET must not inherit the POST write limit")
                .isEqualTo(50);
    }

    @Test
    @DisplayName("first matching route wins, so ordering is significant")
    void firstMatchWins() {
        var props = new PolicyProperties();
        props.setDefaultRule(rule(50));
        props.setRoutes(java.util.List.of(
                route("specific", "/api/orders/bulk", "POST", 2),
                route("broad", "/api/orders/**", "POST", 20)));

        var resolver = new PolicyResolver(props);
        assertThat(resolver.resolve(null, "POST", "/api/orders/bulk").name()).isEqualTo("specific");
        assertThat(resolver.resolve(null, "POST", "/api/orders/single").name()).isEqualTo("broad");
    }

    @Test
    @DisplayName("a tenant override outranks even a matching route rule")
    void tenantOverrideHasHighestPrecedence() {
        var props = new PolicyProperties();
        props.setDefaultRule(rule(50));
        props.setRoutes(java.util.List.of(route("search", "/api/search", "GET", 10)));
        props.setTenantOverrides(java.util.Map.of("enterprise", rule(9999)));

        var resolver = new PolicyResolver(props);

        assertThat(resolver.resolve("enterprise", "GET", "/api/search").limit()).isEqualTo(9999);
        assertThat(resolver.resolve("free-tier", "GET", "/api/search").limit()).isEqualTo(10);
    }

    @Test
    @DisplayName("reload swaps the whole rule set atomically and takes effect immediately")
    void reloadAppliesNewRules() {
        var props = new PolicyProperties();
        props.setDefaultRule(rule(50));
        var resolver = new PolicyResolver(props);
        assertThat(resolver.resolve(null, "GET", "/x").limit()).isEqualTo(50);

        props.setDefaultRule(rule(500));
        resolver.reload(props);

        assertThat(resolver.resolve(null, "GET", "/x").limit()).isEqualTo(500);
    }

    @Test
    @DisplayName("ant wildcards match nested paths")
    void supportsAntPatterns() {
        var props = new PolicyProperties();
        props.setDefaultRule(rule(50));
        props.setRoutes(java.util.List.of(route("admin", "/admin/**", null, 5)));
        var resolver = new PolicyResolver(props);

        assertThat(resolver.resolve(null, "GET", "/admin/users/42/roles").name()).isEqualTo("admin");
        assertThat(resolver.resolve(null, "DELETE", "/admin/x").name())
                .as("a null method means any method")
                .isEqualTo("admin");
    }

    @Test
    @DisplayName("invalid policies are rejected at construction, not at request time")
    void rejectsInvalidPolicy() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> new RateLimitPolicy("bad", Algorithm.TOKEN_BUCKET, 0, Duration.ofMinutes(1), true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("limit must be >= 1");

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> new RateLimitPolicy("bad", Algorithm.TOKEN_BUCKET, 5, Duration.ZERO, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("window must be positive");
    }
}
