package com.vortox.agent.gateway;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** MCP tool names are sent to Vortox with their server, tool and the run's tenant; others go local. */
class GatewayToolExecutorMcpTest {

    private final List<String> calls = new ArrayList<>();

    private final VortoxGateway gateway = new VortoxGateway("http://vortox", "vsk_x", "i1") {
        @Override
        public String callMcpTool(String server, String tool, Map<String, Object> arguments, String tenantCode) {
            calls.add(server + "|" + tool + "|" + arguments + "|" + tenantCode);
            return "{\"result\":\"ok\"}";
        }
    };

    @Test
    void anMcpToolGoesToVortoxWithItsRoute() {
        GatewayToolExecutor executor = new GatewayToolExecutor(gateway, (n, p, r) -> "local", "CUBE",
                Map.of("mcp_JIRA_get", new GatewayToolExecutor.McpRoute("Atlassian - JIRA", "get")));

        String out = executor.execute("mcp_JIRA_get", Map.of("key", "STX-1"), "run-1");

        assertEquals("{\"result\":\"ok\"}", out);
        assertEquals(List.of("Atlassian - JIRA|get|{key=STX-1}|CUBE"), calls);
    }

    @Test
    void otherToolsStayWithTheDelegate() {
        GatewayToolExecutor executor = new GatewayToolExecutor(gateway, (n, p, r) -> "local:" + n, "CUBE",
                Map.of("mcp_JIRA_get", new GatewayToolExecutor.McpRoute("JIRA", "get")));

        assertEquals("local:my_skill", executor.execute("my_skill", Map.of(), "run-1"));
        assertTrue(calls.isEmpty());
    }

    @Test
    void theOldConstructorRoutesNoMcpTools() {
        GatewayToolExecutor executor = new GatewayToolExecutor(gateway, (n, p, r) -> "local:" + n);

        assertEquals("local:mcp_JIRA_get", executor.execute("mcp_JIRA_get", Map.of(), "run-1"));
        assertTrue(calls.isEmpty());
    }
}
