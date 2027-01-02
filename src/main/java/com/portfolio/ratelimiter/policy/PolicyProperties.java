package com.portfolio.ratelimiter.policy;

import com.portfolio.ratelimiter.core.Algorithm;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Externalised limiter configuration.
 *
 * <p>Bound with {@code @ConfigurationProperties} + {@code @Validated} so a malformed rule fails at
 * startup with a precise message instead of throwing at 3am on the request path. Annotated
 * {@code @RefreshScope}-compatible shape: the resolver reads through this object on every lookup,
 * so swapping the backing instance hot-reloads policies without a restart.
 */
@Validated
@ConfigurationProperties(prefix = "ratelimit")
public class PolicyProperties {

    /** Applied when no route rule matches. Guarantees the gateway is never accidentally unlimited. */
    @NotNull @Valid
    private Rule defaultRule = Rule.defaults();

    /** Ordered route rules; first match wins, so put specific patterns above broad ones. */
    @Valid
    private List<RouteRule> routes = new ArrayList<>();

    /** Per-tenant overrides keyed by tenant id, e.g. an enterprise plan with a higher ceiling. */
    @Valid
    private Map<String, Rule> tenantOverrides = new LinkedHashMap<>();

    /** Known API keys: the SHA-256 of the key, in lower-case hex, to the tenant it belongs to. */
    private Map<String, String> apiKeys = new LinkedHashMap<>();

    public Map<String, String> getApiKeys() {
        return apiKeys;
    }

    public void setApiKeys(Map<String, String> apiKeys) {
        this.apiKeys = apiKeys;
    }

    public Rule getDefaultRule() {
        return defaultRule;
    }

    public void setDefaultRule(Rule defaultRule) {
        this.defaultRule = defaultRule;
    }

    public List<RouteRule> getRoutes() {
        return routes;
    }

    public void setRoutes(List<RouteRule> routes) {
        this.routes = routes;
    }

    public Map<String, Rule> getTenantOverrides() {
        return tenantOverrides;
    }

    public void setTenantOverrides(Map<String, Rule> tenantOverrides) {
        this.tenantOverrides = tenantOverrides;
    }

    /** A single limit definition in its configuration form. */
    public static class Rule {
        @NotNull
        private Algorithm algorithm = Algorithm.TOKEN_BUCKET;

        @Min(1)
        private long limit = 100;

        @NotNull
        private Duration window = Duration.ofMinutes(1);

        /**
         * Failure posture. Defaults to true (admit on backend outage) because for most APIs a
         * limiter outage should not become an availability outage. Endpoints protecting an
         * expensive or abusable resource should set this to false explicitly.
         */
        private boolean failOpen = true;

        static Rule defaults() {
            return new Rule();
        }

        public RateLimitPolicy toPolicy(String name) {
            return new RateLimitPolicy(name, algorithm, limit, window, failOpen);
        }

        public Algorithm getAlgorithm() {
            return algorithm;
        }

        public void setAlgorithm(Algorithm algorithm) {
            this.algorithm = algorithm;
        }

        public long getLimit() {
            return limit;
        }

        public void setLimit(long limit) {
            this.limit = limit;
        }

        public Duration getWindow() {
            return window;
        }

        public void setWindow(Duration window) {
            this.window = window;
        }

        public boolean isFailOpen() {
            return failOpen;
        }

        public void setFailOpen(boolean failOpen) {
            this.failOpen = failOpen;
        }
    }

    /** A rule bound to an Ant-style path pattern and optional HTTP method. */
    public static class RouteRule extends Rule {
        @NotNull
        private String pattern;

        /** Null means "any method". */
        private String method;

        /** Stable name used in metrics and Redis keys; derived from the pattern when absent. */
        private String name;

        public String getPattern() {
            return pattern;
        }

        public void setPattern(String pattern) {
            this.pattern = pattern;
        }

        public String getMethod() {
            return method;
        }

        public void setMethod(String method) {
            this.method = method;
        }

        public String getName() {
            return name != null ? name : pattern.replaceAll("[^a-zA-Z0-9]+", "_");
        }

        public void setName(String name) {
            this.name = name;
        }
    }
}
