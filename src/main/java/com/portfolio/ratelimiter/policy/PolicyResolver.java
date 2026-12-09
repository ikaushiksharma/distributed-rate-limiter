package com.portfolio.ratelimiter.policy;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;

/**
 * Resolves the policy that applies to a given (tenant, method, path) triple.
 *
 * <p>Precedence, highest first:
 * <ol>
 *   <li>tenant override — an enterprise customer's negotiated ceiling
 *   <li>first matching route rule — endpoint-specific protection
 *   <li>default rule — the catch-all safety net
 * </ol>
 *
 * <p>Thread-safety by immutability: the whole rule set is held in a single {@link AtomicReference}
 * to an immutable snapshot. A hot reload swaps the reference in one atomic write, so readers on the
 * request path never see a half-updated configuration and never take a lock. This is far cheaper
 * than synchronising every lookup, which is the hottest path in the service.
 */
@Component
public class PolicyResolver {

    private final AntPathMatcher pathMatcher = new AntPathMatcher();
    private final AtomicReference<Snapshot> snapshot = new AtomicReference<>();

    public PolicyResolver(PolicyProperties properties) {
        reload(properties);
    }

    /** Atomically replaces the active rule set. Safe to call while requests are in flight. */
    public final void reload(PolicyProperties properties) {
        snapshot.set(Snapshot.from(properties));
    }

    public RateLimitPolicy resolve(String tenantId, String method, String path) {
        Snapshot active = snapshot.get();

        // Null guard is load-bearing: anonymous traffic has no tenant, and an immutable map
        // (Map.of / toUnmodifiableMap) throws NullPointerException on a null-key lookup rather
        // than returning null. Caught by PolicyResolverTest#fallsBackToDefault.
        if (tenantId != null) {
            RateLimitPolicy override = active.tenantPolicies().get(tenantId);
            if (override != null) {
                return override;
            }
        }

        for (CompiledRoute route : active.routes()) {
            if (route.matches(pathMatcher, method, path)) {
                return route.policy();
            }
        }

        return active.defaultPolicy();
    }

    /** Immutable view of the configuration, swapped wholesale on reload. */
    private record Snapshot(
            RateLimitPolicy defaultPolicy,
            List<CompiledRoute> routes,
            Map<String, RateLimitPolicy> tenantPolicies) {

        static Snapshot from(PolicyProperties props) {
            List<CompiledRoute> compiled = props.getRoutes().stream()
                    .map(r -> new CompiledRoute(
                            r.getPattern(),
                            r.getMethod() == null ? null : r.getMethod().toUpperCase(),
                            r.toPolicy(r.getName())))
                    .toList();

            Map<String, RateLimitPolicy> tenants = props.getTenantOverrides().entrySet().stream()
                    .collect(java.util.stream.Collectors.toUnmodifiableMap(
                            Map.Entry::getKey,
                            e -> e.getValue().toPolicy("tenant_" + e.getKey())));

            return new Snapshot(props.getDefaultRule().toPolicy("default"), compiled, tenants);
        }
    }

    private record CompiledRoute(String pattern, String method, RateLimitPolicy policy) {
        boolean matches(AntPathMatcher matcher, String requestMethod, String requestPath) {
            if (method != null && !method.equals(requestMethod)) {
                return false;
            }
            return matcher.match(pattern, requestPath);
        }
    }
}
