package com.vortox.sidecar.service;

import com.vortox.agent.AnthropicClient;
import com.vortox.agent.LlmClient;
import com.vortox.agent.gateway.VortoxGateway;
import com.vortox.agent.spi.ActivityListener;
import com.vortox.sidecar.api.AgentRunRequest;
import com.vortox.sidecar.api.AgentRunResponse;
import com.vortox.sidecar.skill.ScriptToolExecutor;
import com.vortox.sidecar.skill.SkillRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A sidecar run linked to a Vortox agent can call that agent's MCP tools, through Vortox (spec sidecarMcp). */
class AgentServiceMcpTest {

    private final List<List<Map<String, Object>>> toolsOffered = new ArrayList<>();
    private VortoxGateway gateway;
    private AgentService service;

    @BeforeEach
    void setUp(@TempDir Path tmp) {
        SkillRegistry registry = new SkillRegistry();
        ReflectionTestUtils.setField(registry, "skillsPath", tmp.resolve("skills").toString());
        ScriptToolExecutor scripts = mock(ScriptToolExecutor.class);
        when(scripts.forTenant(any())).thenReturn((name, params, runId) -> "{\"local\":true}");

        // First turn asks for the MCP tool, second answers.
        LlmClient llm = (system, messages, tools, apiKey, model) -> {
            toolsOffered.add(tools);
            AnthropicClient.ClaudeResponse r = new AnthropicClient.ClaudeResponse();
            if (toolsOffered.size() == 1) {
                r.setContent(List.of(AnthropicClient.ContentBlock.toolUse("tu1", "mcp_JIRA_getJiraIssue",
                        Map.of("issueIdOrKey", "STX-1"))));
                r.setStopReason("tool_use");
            } else {
                r.setContent(List.of(AnthropicClient.ContentBlock.text("STX-1 is open")));
                r.setStopReason("end_turn");
            }
            return r;
        };
        service = new AgentService(registry, scripts) {
            @Override
            LlmClient resolveLlmClient(String provider, String baseUrl) {
                return llm;
            }
        };
        ReflectionTestUtils.setField(service, "defaultModel", "m");
        ReflectionTestUtils.setField(service, "defaultMaxTokens", 1000);

        gateway = mock(VortoxGateway.class);
        ReflectionTestUtils.setField(service, "vortoxGateway", gateway);
        service.setMcpToolCatalog(new McpToolCatalog(gateway));
    }

    private void linkedAgent() {
        AnthropicKeyRefreshService keys = mock(AnthropicKeyRefreshService.class);
        when(keys.getAgentConfig(any())).thenReturn(Map.of("agentId", "tnam-agent", "apiKey", "sk-agent"));
        ReflectionTestUtils.setField(service, "anthropicKeyRefreshService", keys);
    }

    private AgentRunResponse run() {
        return service.run(new AgentRunRequest("Is STX-1 open?", null, null, null, 5, null, null, null, "CUBE"),
                "run-1", ActivityListener.NOOP);
    }

    @Test
    void theModelCallsTheAgentsMcpToolThroughVortox() {
        linkedAgent();
        when(gateway.fetchMcpTools("CUBE")).thenReturn(List.of(Map.of(
                "name", "mcp_JIRA_getJiraIssue", "server", "JIRA", "tool", "getJiraIssue",
                "description", "[MCP:JIRA] read an issue", "input_schema", Map.of("type", "object"))));
        when(gateway.callMcpTool("JIRA", "getJiraIssue", Map.of("issueIdOrKey", "STX-1"), "CUBE"))
                .thenReturn("{\"result\":\"STX-1: Open\"}");

        AgentRunResponse r = run();

        assertThat(r.status()).isEqualTo("SUCCESS");
        assertThat(r.result()).isEqualTo("STX-1 is open");
        assertThat(toolsOffered.get(0)).extracting(t -> t.get("name")).contains("mcp_JIRA_getJiraIssue");
        verify(gateway).callMcpTool("JIRA", "getJiraIssue", Map.of("issueIdOrKey", "STX-1"), "CUBE");
    }

    @Test
    void aRunWithNoLinkedAgentDoesNotAskForMcpTools() {
        ReflectionTestUtils.setField(service, "envApiKey", "sk-env");

        run();

        verify(gateway, never()).fetchMcpTools(anyString());
        verify(gateway, never()).callMcpTool(any(), any(), any(), any());
    }
}
