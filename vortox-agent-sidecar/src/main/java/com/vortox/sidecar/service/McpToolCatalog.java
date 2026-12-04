package com.vortox.sidecar.service;

import com.vortox.agent.gateway.GatewayToolExecutor.McpRoute;
import com.vortox.agent.gateway.VortoxGateway;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * The MCP tools of each tenant's linked Vortox agent, as Vortox lists them (Vortox spec sidecarMcp).
 *
 * <p>Kept for {@link #TTL_MILLIS} per tenant, so a chat does not ask Vortox before every message while a
 * change to the agent's servers in Vortox still arrives within about a minute. A fetch that fails gives
 * no MCP tools for the same minute (the gateway cannot tell it apart from "no servers").
 */
public class McpToolCatalog {

    static final long TTL_MILLIS = 60_000;

    /** What one run offers the model, and where each tool lives in Vortox. */
    public record Tools(List<Map<String, Object>> definitions, Map<String, McpRoute> routes) {
        static final Tools NONE = new Tools(List.of(), Map.of());
    }

    private record Entry(List<Map<String, Object>> raw, long fetchedAt) {}

    private final VortoxGateway gateway;
    private final LongSupplier clock;
    private final Map<String, Entry> byTenant = new ConcurrentHashMap<>();

    public McpToolCatalog(VortoxGateway gateway) {
        this(gateway, System::currentTimeMillis);
    }

    McpToolCatalog(VortoxGateway gateway, LongSupplier clock) {
        this.gateway = gateway;
        this.clock = clock;
    }

    /**
     * The tenant's MCP tools, minus any whose name is already taken (a skill or a gateway tool wins:
     * the Messages API refuses a request that names a tool twice).
     */
    public Tools forTenant(String tenantCode, Collection<String> takenNames) {
        List<Map<String, Object>> raw = fetch(tenantCode);
        if (raw.isEmpty()) return Tools.NONE;
        Set<String> taken = takenNames != null ? Set.copyOf(takenNames) : Set.of();
        List<Map<String, Object>> definitions = new ArrayList<>();
        Map<String, McpRoute> routes = new LinkedHashMap<>();
        for (Map<String, Object> t : raw) {
            if (!(t.get("name") instanceof String name) || name.isBlank()) continue;
            if (!(t.get("server") instanceof String server) || !(t.get("tool") instanceof String tool)) continue;
            if (taken.contains(name) || routes.containsKey(name)) continue;
            Map<String, Object> def = new LinkedHashMap<>();
            def.put("name", name);
            def.put("description", t.getOrDefault("description", tool));
            def.put("input_schema", t.getOrDefault("input_schema", Map.of("type", "object", "properties", Map.of())));
            definitions.add(def);
            routes.put(name, new McpRoute(server, tool));
        }
        return new Tools(List.copyOf(definitions), Map.copyOf(routes));
    }

    private List<Map<String, Object>> fetch(String tenantCode) {
        String key = tenantCode == null ? "" : tenantCode;
        long now = clock.getAsLong();
        Entry cached = byTenant.get(key);
        if (cached != null && now - cached.fetchedAt() < TTL_MILLIS) return cached.raw();
        List<Map<String, Object>> raw = gateway.fetchMcpTools(tenantCode);
        // An empty answer may be "no servers" or "Vortox unreachable" — kept either way, briefly, so
        // an agent without servers does not cost a round trip per message.
        byTenant.put(key, new Entry(raw != null ? raw : List.of(), now));
        return raw != null ? raw : List.of();
    }
}
