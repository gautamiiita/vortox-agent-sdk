package com.vortox.sidecar.service;

import com.vortox.agent.gateway.GatewayToolExecutor.McpRoute;
import com.vortox.agent.gateway.VortoxGateway;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class McpToolCatalogTest {

    private final VortoxGateway gateway = mock(VortoxGateway.class);
    private final AtomicLong now = new AtomicLong(1_000_000);
    private final McpToolCatalog catalog = new McpToolCatalog(gateway, now::get);

    private static Map<String, Object> tool(String name, String server, String tool) {
        return Map.of("name", name, "server", server, "tool", tool, "description", "d",
                "input_schema", Map.of("type", "object"));
    }

    @Test
    void routesEachNameToItsServerAndTool() {
        when(gateway.fetchMcpTools("CUBE")).thenReturn(List.of(tool("mcp_JIRA_get", "JIRA", "get")));

        McpToolCatalog.Tools tools = catalog.forTenant("CUBE", List.of());

        assertThat(tools.routes()).containsEntry("mcp_JIRA_get", new McpRoute("JIRA", "get"));
        assertThat(tools.definitions().get(0)).containsOnlyKeys("name", "description", "input_schema");
    }

    @Test
    void aSkillKeepsItsNameOverAnMcpTool() {
        when(gateway.fetchMcpTools("CUBE")).thenReturn(List.of(
                tool("search", "JIRA", "search"), tool("mcp_JIRA_get", "JIRA", "get")));

        McpToolCatalog.Tools tools = catalog.forTenant("CUBE", List.of("search"));

        assertThat(tools.routes()).containsOnlyKeys("mcp_JIRA_get");
    }

    @Test
    void keptForAMinutePerTenantThenAskedAgain() {
        when(gateway.fetchMcpTools("CUBE")).thenReturn(List.of(tool("mcp_JIRA_get", "JIRA", "get")));
        when(gateway.fetchMcpTools("ARENA")).thenReturn(List.of());

        catalog.forTenant("CUBE", List.of());
        catalog.forTenant("CUBE", List.of());
        assertThat(catalog.forTenant("ARENA", List.of()).routes()).isEmpty();
        verify(gateway, times(1)).fetchMcpTools("CUBE");

        now.addAndGet(McpToolCatalog.TTL_MILLIS);
        catalog.forTenant("CUBE", List.of());
        verify(gateway, times(2)).fetchMcpTools("CUBE");
    }

    @Test
    void entriesWithoutServerOrToolAreIgnored() {
        when(gateway.fetchMcpTools(null)).thenReturn(List.of(Map.of("name", "broken")));

        assertThat(catalog.forTenant(null, List.of()).definitions()).isEmpty();
    }
}
