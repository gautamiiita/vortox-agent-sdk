package com.vortox.agent.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * HTTP client that bridges embedded SDK instances to the Vortox control plane.
 *
 * Calls /api/sdk/v1/ on the Vortox backend for skill retrieval, run tracking,
 * notifications, memory persistence, and approval gates.
 */
public class VortoxGateway {

    private static final Logger log = LoggerFactory.getLogger(VortoxGateway.class);
    private static final int CONNECT_TIMEOUT_SECONDS = 10;
    private static final int REQUEST_TIMEOUT_SECONDS = 30;

    private final String baseUrl;
    private final String apiKey;
    private final String instanceId;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    /** Anthropic API key delivered by the Vortox backend at registration time. */
    private volatile String registrationAnthropicKey = null;

    public VortoxGateway(String baseUrl, String apiKey, String instanceId) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey != null ? apiKey : "";
        this.instanceId = instanceId;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                .build();
        this.objectMapper = new ObjectMapper();
    }

    public String getBaseUrl()    { return baseUrl; }
    public String getInstanceId() { return instanceId; }

    /** Returns the Anthropic API key provided by Vortox at registration, or null if not set. */
    public String getRegistrationAnthropicKey() { return registrationAnthropicKey; }

    // ── Skills ────────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> fetchSkills() {
        return fetchSkills(null);
    }

    /** Skills visible to one tenant: the shared tier plus that tenant's own. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> fetchSkills(String tenantCode) {
        try {
            String json = get("/api/sdk/v1/skills", tenantCode);
            return objectMapper.readValue(json, List.class);
        } catch (Exception e) {
            log.warn("Failed to fetch skills from Vortox (tenant={}): {}", tenantCode, e.getMessage());
            return List.of();
        }
    }

    /**
     * Raw {@code GET} against the SDK gateway on behalf of one tenant, for callers that need the
     * response body rather than a parsed shape (the skill-sync service parses its own).
     */
    public String getForTenant(String path, String tenantCode) throws Exception {
        return get(path, tenantCode);
    }

    // ── Instance lifecycle ────────────────────────────────────────────────────

    public void registerInstance(String applicationName, String version) {
        registerInstance(applicationName, version, null);
    }

    @SuppressWarnings("unchecked")
    public void registerInstance(String applicationName, String version, String callbackUrl) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("instanceId", instanceId);
            body.put("applicationName", applicationName != null ? applicationName : "unknown");
            body.put("version", version != null ? version : "0.0.0");
            if (callbackUrl != null && !callbackUrl.isBlank()) {
                body.put("callbackUrl", callbackUrl);
            }
            String responseJson = post("/api/sdk/v1/instances/register", body);
            // Cache the Anthropic key if the backend delivered one at registration time.
            // This avoids a separate /config round-trip on sidecar startup.
            try {
                Map<String, Object> response = objectMapper.readValue(responseJson, Map.class);
                String anthropicKey = (String) response.get("anthropicApiKey");
                if (anthropicKey != null && !anthropicKey.isBlank()) {
                    registrationAnthropicKey = anthropicKey;
                    log.info("Anthropic API key received from Vortox at registration (prefix: {}...)",
                            anthropicKey.substring(0, Math.min(12, anthropicKey.length())));
                }
            } catch (Exception parseEx) {
                log.debug("Could not parse registration response: {}", parseEx.getMessage());
            }
            log.info("Registered SDK instance '{}' with Vortox at {} (callbackUrl={})",
                    instanceId, baseUrl, callbackUrl != null ? callbackUrl : "none");
        } catch (Exception e) {
            log.warn("Failed to register SDK instance with Vortox: {}", e.getMessage());
        }
    }

    public void deregisterInstance() {
        try {
            delete("/api/sdk/v1/instances/" + instanceId);
            log.info("Deregistered SDK instance '{}' from Vortox", instanceId);
        } catch (Exception e) {
            log.warn("Failed to deregister SDK instance: {}", e.getMessage());
        }
    }

    // ── Run tracking ──────────────────────────────────────────────────────────

    public void createRun(String runId, String agentId, String task, String model) {
        createRun(runId, agentId, task, model, null);
    }

    /**
     * Records a run for one tenant. The tenant travels as a header, not in the body: Vortox stamps
     * the run from the <em>resolved</em> tenant so a caller cannot attribute its usage — or its quota
     * consumption — to somebody else.
     */
    public void createRun(String runId, String agentId, String task, String model, String tenantCode) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("runId", runId);
            body.put("agentId", agentId != null ? agentId : "sdk-agent");
            body.put("instanceId", instanceId);
            body.put("task", task != null ? task : "");
            body.put("model", model != null ? model : "");
            post("/api/sdk/v1/runs", body, tenantCode);
        } catch (Exception e) {
            // Deliberately WARN, not DEBUG. This is the usage record the platform bills and enforces
            // quotas on, so losing it must not be silent — a pooled key with no tenant code drops
            // every run on the floor, and at DEBUG the only symptom is an empty tracking screen.
            log.warn("Run {} was NOT recorded in Vortox (tenant={}): {}", runId, tenantCode,
                    e.getMessage());
        }
    }

    public void updateRun(String runId, String status, String result, int inputTokens, int outputTokens) {
        updateRun(runId, status, result, inputTokens, outputTokens, null);
    }

    /** The tenant must match the one the run was created under, or Vortox refuses the update. */
    public void updateRun(String runId, String status, String result, int inputTokens, int outputTokens,
                          String tenantCode) {
        updateRun(runId, status, result, new RunUsage(inputTokens, outputTokens, 0, 0, 0), tenantCode);
    }

    /**
     * What one stretch of a run used. {@code inputTokens} is only the input the model read fresh; on
     * Anthropic most of a run's input is cache writes and cache reads, so a report without them showed
     * a JIRA lookup as 4 input tokens and was priced at a fraction of its cost (found 2026-12-22).
     *
     * @param cacheWrite1hTokens the part of {@code cacheWriteTokens} written to one-hour entries, which
     *                           cost more than five-minute ones
     */
    public record RunUsage(long inputTokens, long outputTokens, long cacheWriteTokens,
                           long cacheWrite1hTokens, long cacheReadTokens) {}

    /**
     * Reports a run's status and what this stretch of it used. Vortox adds the usage to the run, so a
     * run that waits for an approval and is resumed reports each stretch once.
     */
    public void updateRun(String runId, String status, String result, RunUsage usage, String tenantCode) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("status", status);
            if (result != null) body.put("result", result);
            body.put("inputTokens", usage.inputTokens());
            body.put("outputTokens", usage.outputTokens());
            body.put("cacheCreationTokens", usage.cacheWriteTokens());
            body.put("cacheCreation1hTokens", usage.cacheWrite1hTokens());
            body.put("cacheReadTokens", usage.cacheReadTokens());
            put("/api/sdk/v1/runs/" + runId, body, tenantCode);
        } catch (Exception e) {
            // Same reasoning as createRun: a run left at RUNNING with no token counts is a silent
            // hole in usage and quota accounting.
            log.warn("Run {} result was NOT recorded in Vortox (tenant={}): {}", runId, tenantCode,
                    e.getMessage());
        }
    }

    /**
     * Sends one report about a run and answers Vortox's HTTP status, for a caller that sends it again
     * until it arrives. {@code path} is below {@code /api/sdk/v1/runs}, or empty to record a new run.
     *
     * @throws java.io.IOException when there was no answer; the report may still have arrived
     */
    public int sendRunReport(String path, Map<String, Object> body, String tenantCode)
            throws java.io.IOException, InterruptedException {
        HttpRequest.BodyPublisher json = HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body));
        HttpRequest.Builder req = withTenant(HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/sdk/v1/runs" + path))
                .header("Content-Type", "application/json")
                .header("X-Vortox-Api-Key", apiKey)
                .header("X-Sdk-Instance-Id", instanceId)
                .header("X-Vortox-Run-Report", "true")
                .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS)), tenantCode);
        return httpClient.send((path.isEmpty() ? req.POST(json) : req.PUT(json)).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    // ── Notifications ─────────────────────────────────────────────────────────

    public String sendNotification(String channel, String target, String subject, String message) {
        try {
            Map<String, Object> body = Map.of(
                    "channel", channel != null ? channel : "default",
                    "target", target != null ? target : "",
                    "subject", subject != null ? subject : "Notification",
                    "message", message != null ? message : ""
            );
            String response = post("/api/sdk/v1/notifications", body);
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = objectMapper.readValue(response, Map.class);
            return (String) parsed.getOrDefault("result", "sent");
        } catch (Exception e) {
            log.warn("Failed to send notification via Vortox: {}", e.getMessage());
            return "error: " + e.getMessage();
        }
    }

    // ── Skill proposal ────────────────────────────────────────────────────────

    public String proposeSkill(String agentId, Map<String, Object> skillDef) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("agentId", agentId != null ? agentId : "sdk-agent");
            body.put("skill", skillDef);
            String response = post("/api/sdk/v1/skills/propose", body);
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = objectMapper.readValue(response, Map.class);
            return (String) parsed.getOrDefault("result", "proposed");
        } catch (Exception e) {
            log.warn("Failed to propose skill via Vortox: {}", e.getMessage());
            return "error: " + e.getMessage();
        }
    }

    // ── Memory ────────────────────────────────────────────────────────────────

    public void storeMemory(String agentId, String key, String content, String type, int importance) {
        try {
            Map<String, Object> body = Map.of(
                    "agentId", agentId,
                    "key", key,
                    "content", content != null ? content : "",
                    "type", type != null ? type : "CONTEXT",
                    "importance", importance
            );
            post("/api/sdk/v1/memory/store", body);
        } catch (Exception e) {
            log.debug("Memory store unavailable: {}", e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> recallMemory(String agentId, String query) {
        try {
            String url = "/api/sdk/v1/memory/recall?agentId=" + URLEncoder.encode(agentId, StandardCharsets.UTF_8);
            if (query != null && !query.isBlank()) {
                url += "&query=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
            }
            String json = get(url);
            return objectMapper.readValue(json, List.class);
        } catch (Exception e) {
            log.debug("Memory recall unavailable: {}", e.getMessage());
            return List.of();
        }
    }

    // ── MCP (the linked agent's servers, called through Vortox) ──────────────

    /** An MCP call can run a search or a report on the far side; longer than an ordinary gateway call. */
    private static final int MCP_CALL_TIMEOUT_SECONDS = 120;

    /**
     * The MCP tools of the agent this deployment (and tenant) is linked to in Vortox: each entry has
     * {@code name}, {@code server}, {@code tool}, {@code description} and {@code input_schema}. No
     * credentials: calls go back through {@link #callMcpTool}. Empty when Vortox cannot be reached or
     * the agent has no servers — a run then simply has no MCP tools.
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> fetchMcpTools(String tenantCode) {
        try {
            return objectMapper.readValue(get("/api/sdk/v1/mcp/tools", tenantCode), List.class);
        } catch (Exception e) {
            log.warn("Could not fetch MCP tools from Vortox (tenant={}): {}", tenantCode, e.getMessage());
            return List.of();
        }
    }

    /**
     * Calls one MCP tool through Vortox, which connects with the server's own credentials. Returns the
     * JSON Vortox answers: {@code {"result": "..."}} or {@code {"error": "..."}}, both meant for the model.
     */
    public String callMcpTool(String server, String tool, Map<String, Object> arguments, String tenantCode) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("server", server);
            body.put("tool", tool);
            body.put("arguments", arguments != null ? arguments : Map.of());
            return post("/api/sdk/v1/mcp/call", body, tenantCode, MCP_CALL_TIMEOUT_SECONDS);
        } catch (Exception e) {
            log.warn("MCP call {}/{} through Vortox failed (tenant={}): {}", server, tool, tenantCode, e.getMessage());
            try {
                return objectMapper.writeValueAsString(Map.of("error", "MCP call failed: " + e.getMessage()));
            } catch (Exception ignored) {
                return "{\"error\":\"MCP call failed\"}";
            }
        }
    }

    // ── Approvals ─────────────────────────────────────────────────────────────

    public String createApproval(String agentId, String runId, String question, String context) {
        try {
            Map<String, Object> body = Map.of(
                    "instanceId", instanceId,
                    "agentId", agentId != null ? agentId : "",
                    "runId", runId != null ? runId : "",
                    "question", question != null ? question : "",
                    "context", context != null ? context : ""
            );
            String response = post("/api/sdk/v1/approvals", body);
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = objectMapper.readValue(response, Map.class);
            return (String) parsed.get("approvalId");
        } catch (Exception e) {
            log.warn("Failed to create approval request: {}", e.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> pollApproval(String approvalId) {
        try {
            String json = get("/api/sdk/v1/approvals/" + approvalId);
            return objectMapper.readValue(json, Map.class);
        } catch (Exception e) {
            log.debug("Approval poll unavailable: {}", e.getMessage());
            return Map.of("status", "PENDING");
        }
    }

    // ── HTTP helpers ──────────────────────────────────────────────────────────

    /**
     * The header that tells Vortox which tenant a call is for.
     *
     * <p>The API key identifies the <em>deployment</em>; when that deployment is embedded in a host
     * application serving many tenants, the tenant travels per request as the host's own code (TNAM
     * sends {@code CUBE}). Vortox resolves it against registrations made for this application and
     * refuses anything unregistered, so this is a scope selector, never a credential — and the
     * application type is taken from the authenticated key, not sent from here.
     */
    public static final String TENANT_CODE_HEADER = "X-Vortox-Tenant-Code";

    private String get(String path) throws Exception {
        return get(path, null);
    }

    /** As {@link #get(String)}, scoped to one tenant when {@code tenantCode} is non-blank. */
    private String get(String path, String tenantCode) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .header("X-Vortox-Api-Key", apiKey)
                .header("X-Sdk-Instance-Id", instanceId);
        if (tenantCode != null && !tenantCode.isBlank()) {
            builder.header(TENANT_CODE_HEADER, tenantCode);
        }
        HttpRequest req = builder
                .GET()
                .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400) {
            throw new RuntimeException("HTTP " + resp.statusCode() + " from " + path + ": " + resp.body());
        }
        return resp.body();
    }

    private String post(String path, Object body) throws Exception {
        return post(path, body, null);
    }

    private String post(String path, Object body, String tenantCode) throws Exception {
        return post(path, body, tenantCode, REQUEST_TIMEOUT_SECONDS);
    }

    private String post(String path, Object body, String tenantCode, int timeoutSeconds) throws Exception {
        String json = objectMapper.writeValueAsString(body);
        HttpRequest req = withTenant(HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .header("X-Vortox-Api-Key", apiKey)
                .header("X-Sdk-Instance-Id", instanceId), tenantCode)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400) {
            throw new RuntimeException("HTTP " + resp.statusCode() + " from " + path + ": " + resp.body());
        }
        return resp.body();
    }

    private void put(String path, Object body) throws Exception {
        put(path, body, null);
    }

    private void put(String path, Object body, String tenantCode) throws Exception {
        String json = objectMapper.writeValueAsString(body);
        HttpRequest req = withTenant(HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .header("X-Vortox-Api-Key", apiKey)
                .header("X-Sdk-Instance-Id", instanceId), tenantCode)
                .PUT(HttpRequest.BodyPublishers.ofString(json))
                .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400) {
            throw new RuntimeException("HTTP " + resp.statusCode() + " from " + path + ": " + resp.body());
        }
    }

    private static HttpRequest.Builder withTenant(HttpRequest.Builder builder, String tenantCode) {
        if (tenantCode != null && !tenantCode.isBlank()) {
            builder.header(TENANT_CODE_HEADER, tenantCode);
        }
        return builder;
    }

    private void delete(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .header("X-Vortox-Api-Key", apiKey)
                .header("X-Sdk-Instance-Id", instanceId)
                .DELETE()
                .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400) {
            throw new RuntimeException("HTTP " + resp.statusCode() + " from " + path + ": " + resp.body());
        }
    }
}
