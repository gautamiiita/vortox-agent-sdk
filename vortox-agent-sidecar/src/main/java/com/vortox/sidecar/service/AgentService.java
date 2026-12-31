package com.vortox.sidecar.service;

import com.vortox.agent.AgentConfig;
import com.vortox.agent.AgentResult;
import com.vortox.agent.AnthropicClient;
import com.vortox.agent.LlmClient;
import com.vortox.agent.OpenAiCompatibleLlmClient;
import com.vortox.agent.ReactLoop;
import com.vortox.agent.gateway.GatewayMemoryStore;
import com.vortox.agent.gateway.GatewayToolExecutor;
import com.vortox.agent.gateway.VortoxGateway;
import com.vortox.agent.spi.ActivityListener;
import com.vortox.agent.spi.ToolExecutor;
import com.vortox.sidecar.api.AgentRunRequest;
import com.vortox.sidecar.api.AgentRunResponse;
import com.vortox.sidecar.skill.ScriptToolExecutor;
import com.vortox.sidecar.skill.SkillDefinition;
import com.vortox.sidecar.skill.SkillRegistry;
import com.vortox.sidecar.skill.VortoxSkillSyncService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

@Service
public class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);

    /** Refuse to inline anything bigger than this into a JSON response. */
    private static final long MAX_ARTIFACT_BYTES = 8L * 1024 * 1024;

    /**
     * Upper bound on files delivered by one run. Generous enough that a legitimate multi-deliverable
     * answer (a report plus its data, or a file per region) is never truncated, low enough to stop a
     * looping agent inlining an unbounded number of base64 payloads onto one response. Anything
     * dropped is logged by name — see {@link #extractArtifacts}.
     */
    private static final int MAX_ARTIFACTS_PER_RUN = 10;

    @Value("${sidecar.default-model:claude-sonnet-4-6}")
    private String defaultModel;

    @Value("${ANTHROPIC_API_KEY:}")
    private String envApiKey;

    @Value("${sidecar.max-tokens:4096}")
    private int defaultMaxTokens;

    /**
     * Which model backend a run uses when neither the request nor a linked Vortox agent names one:
     * {@code anthropic} (also blank or {@code claude}), or an OpenAI-compatible server —
     * {@code local}, {@code openai} or {@code openai-compatible}. Vortox always sends the provider
     * for a linked agent, so these {@code sidecar.llm.*} defaults matter for runs without one.
     */
    @Value("${sidecar.llm.provider:}")
    private String defaultLlmProvider;

    /** OpenAI-compatible endpoint when neither the request nor the agent gives one. See {@link #completionsUrl}. */
    @Value("${sidecar.llm.base-url:}")
    private String defaultLlmBaseUrl;

    /**
     * Path appended to an OpenAI-compatible base URL that does not already end in
     * {@code /chat/completions}. Blank keeps the defaults: {@code /v1/chat/completions} for
     * {@code openai}, {@code /api/chat/completions} (the ELCA gateway) for {@code local}.
     */
    @Value("${sidecar.llm.completions-path:}")
    private String llmCompletionsPath;

    /**
     * Key for the OpenAI-compatible endpoint when neither the request nor the agent gives one. Kept
     * apart from {@code ANTHROPIC_API_KEY} so an Anthropic credential is never sent to another host.
     */
    @Value("${sidecar.llm.api-key:}")
    private String defaultLlmApiKey;

    /**
     * Messages API base URL replacing {@code https://api.anthropic.com}, for a gateway or proxy;
     * blank keeps Anthropic. {@code /v1/messages} is appended unless already there.
     */
    @Value("${sidecar.anthropic-base-url:}")
    private String anthropicBaseUrl;

    private static final String OPENAI_COMPLETIONS_URL = "https://api.openai.com/v1/chat/completions";

    /**
     * ReactLoop's built-in {@code execute_command} runs an arbitrary shell command in this
     * container, bypassing {@link ScriptToolExecutor} and therefore its per-run workspace
     * confinement — a single {@code cat /proc/1/environ} would hand the model this container's
     * API keys. {@link AgentConfig.Builder} defaults it on for embedded SDK users who own the
     * process they're running in; the sidecar executes model-chosen commands on a host with
     * bind-mounted skills and workspaces, so it defaults off here and skills are the whole tool
     * surface. Set {@code sidecar.enable-execute-command=true} to opt back in.
     */
    @Value("${sidecar.enable-execute-command:false}")
    private boolean enableExecuteCommand;

    /**
     * Refuse any run that arrives without a customer code.
     *
     * <p>Off by default because a deployment whose host application does not yet send one would stop
     * working entirely — the run executes fine without a code, it just cannot be attributed. Turn it
     * on once the host application reliably sends the code, and unattributed usage becomes
     * impossible rather than merely invisible.
     */
    @Value("${sidecar.require-tenant-code:false}")
    private boolean requireTenantCode;

    /** Used only when neither the request nor a linked Vortox agent supplies one. */
    private static final String DEFAULT_SYSTEM_PROMPT =
            "You are an autonomous AI agent. Use the available skills to complete the task.";

    private final SkillRegistry skillRegistry;
    private final ScriptToolExecutor scriptToolExecutor;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** Optional: present only when vortox.backend.url is configured. */
    @Nullable
    @Autowired(required = false)
    private GatewayMemoryStore gatewayMemoryStore;

    /**
     * Optional: present only when vortox.backend.url is configured. Used to pull a tenant's private
     * skills and secrets the first time that tenant is seen.
     */
    @Nullable
    @Autowired(required = false)
    private VortoxSkillSyncService skillSyncService;

    /** Optional: present only when vortox.backend.url is configured. */
    @Nullable
    @Autowired(required = false)
    private VortoxGateway vortoxGateway;

    /** Optional: present only when vortox.backend.url is configured. */
    @Nullable
    @Autowired(required = false)
    private AnthropicKeyRefreshService anthropicKeyRefreshService;

    /** Optional: present only when vortox.backend.url is configured. Tells Vortox what each run used. */
    @Nullable
    @Autowired(required = false)
    private RunReportService runReports;

    /** The linked agent's MCP tools, per tenant — built from {@link #vortoxGateway} when there is one. */
    @Nullable
    private McpToolCatalog mcpToolCatalog;

    /** For tests: the catalog a run reads its MCP tools from. */
    void setMcpToolCatalog(McpToolCatalog catalog) {
        this.mcpToolCatalog = catalog;
    }

    /**
     * Gates the host application supplies for tools it builds in code, consulted after what the
     * run's skills declare themselves (see {@link ToolApprovalGate}).
     */
    @Autowired(required = false)
    private List<com.vortox.agent.spi.ToolGate> hostGates = List.of();

    /** How long a run waits for a person's decision before the request expires. */
    @Value("${sidecar.approval-ttl-minutes:30}")
    private long approvalTtlMinutes = 30;

    private PendingApprovals pendingApprovals = new PendingApprovals(30 * 60 * 1000L);

    @jakarta.annotation.PostConstruct
    void initApprovals() {
        pendingApprovals = new PendingApprovals(approvalTtlMinutes * 60 * 1000L);
        if (vortoxGateway != null && mcpToolCatalog == null) mcpToolCatalog = new McpToolCatalog(vortoxGateway);
    }

    public AgentService(SkillRegistry skillRegistry, ScriptToolExecutor scriptToolExecutor) {
        this.skillRegistry      = skillRegistry;
        this.scriptToolExecutor = scriptToolExecutor;
    }

    public AgentRunResponse run(AgentRunRequest request) {
        return run(request, UUID.randomUUID().toString(), ActivityListener.NOOP);
    }

    /**
     * Runs the agent under a caller-supplied runId with an {@link ActivityListener} wired in —
     * used by {@link ChatRunService} so its runId (already returned to the widget/poller) is the
     * exact same id {@link com.vortox.agent.ReactLoop} fires progress events under, letting a
     * stream registry keyed by that runId receive them.
     */
    public AgentRunResponse run(AgentRunRequest request, String runId, ActivityListener listener) {
        Prepared p = prepare(request, runId, listener, true);
        if (p.refusal() != null) return p.refusal();
        ReactLoop loop = new ReactLoop(p.config());
        AgentResult result = tracked(p, runId, () -> loop.run(request.task(), runId, null, null, request.task()));
        return finish(p, request, runId, result, loop.cacheWrite1hTokens());
    }

    /**
     * Continues a run that stopped on a tool waiting for a person, with their decision: approved runs
     * the held call (once) and carries on; rejected tells the model it may not. The run is rebuilt
     * from the request it started with — same tenant, tools, gate and model — and the key the
     * decision brings, since the waiting run did not keep one.
     *
     * <p>A decision for a run with nothing waiting, or one that waited past
     * {@code sidecar.approval-ttl-minutes}, is refused (FAILED) and runs nothing.
     */
    public AgentRunResponse resume(String runId, boolean approved, String note, String apiKey,
                                   ActivityListener listener) {
        PendingApprovals.Taken taken = pendingApprovals.take(runId);
        if (taken instanceof PendingApprovals.Expired) {
            return errorResponse(runId, "The approval request expired before it was answered, so nothing "
                    + "was run. Ask again to start over.");
        }
        if (!(taken instanceof PendingApprovals.Found found)) {
            return errorResponse(runId, "No approval is waiting for this run.");
        }
        PendingApprovals.Pending pending = found.pending();
        AgentRunRequest request = withApiKey(pending.request(), apiKey);
        Prepared p = prepare(request, runId, listener, false);
        if (p.refusal() != null) return p.refusal();
        log.info("Agent run {} — resuming after the person {} the held call", runId,
                approved ? "approved" : "rejected");
        ReactLoop loop = new ReactLoop(p.config());
        AgentResult result = tracked(p, runId, () -> loop.resumeDecided(runId, pending.snapshot(),
                pending.assistantContent(), pending.toolUseId(), approved, note, request.task()));
        return finish(p, request, runId, result, loop.cacheWrite1hTokens());
    }

    /** Runs the loop; if it throws, what it used until then is still reported before the error goes on. */
    private AgentResult tracked(Prepared p, String runId, java.util.function.Supplier<AgentResult> loop) {
        try {
            return loop.get();
        } catch (RuntimeException | Error e) {
            if (runReports != null) runReports.failed(runId, "Internal error: " + e.getMessage(), emptyToNull(p.tenantCode()));
            throw e;
        }
    }

    /** The waiting runs — package-private for tests. */
    PendingApprovals pendingApprovals() {
        return pendingApprovals;
    }

    /** Drops approvals nobody answered in time. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 5 * 60 * 1000L)
    public void evictExpiredApprovals() {
        pendingApprovals.evictExpired();
    }

    /** A run's loop configuration, or the response refusing to start it. */
    private record Prepared(AgentConfig config, String tenantCode, AgentRunResponse refusal) {
        static Prepared refused(AgentRunResponse r) { return new Prepared(null, null, r); }
    }

    /**
     * Everything a run needs before the loop starts — shared by {@link #run} and {@link #resume}, so a
     * resumed run cannot differ from the one that paused in tenant, tools, gate or model.
     *
     * @param announce whether to record a new run with Vortox (false when resuming one)
     */
    private Prepared prepare(AgentRunRequest request, String runId, ActivityListener listener, boolean announce) {
        // Agent config from Vortox provides defaults, resolved for THIS run's tenant. A pooled
        // sidecar serves several institutions, and model, system prompt, availableSkills and the
        // agent's own API key all differ per tenant — taking another's would run the wrong agent
        // silently rather than failing.
        if (anthropicKeyRefreshService != null) {
            anthropicKeyRefreshService.checkBeforeRun(emptyToNull(request.tenantCode()));
        }
        java.util.Map<String, Object> agentConfig = anthropicKeyRefreshService != null
                ? anthropicKeyRefreshService.getAgentConfig(emptyToNull(request.tenantCode())) : null;
        String refusal = anthropicKeyRefreshService != null
                ? anthropicKeyRefreshService.refusal(emptyToNull(request.tenantCode())) : null;
        if (refusal != null) {
            log.warn("Run {} refused by Vortox: {}", runId, refusal);
            return Prepared.refused(errorResponse(runId, "Vortox does not allow this assistant to run now: " + refusal));
        }

        String agentProvider = agentConfig != null ? (String) agentConfig.get("provider") : null;
        String agentModel = agentConfig != null ? (String) agentConfig.get("model") : null;
        // The model set in Vortox decides, so cost and quality are controlled in one place. Its
        // provider and address go with it: a request naming another server would otherwise get
        // Vortox's model name, and the agent's key, sent there.
        boolean modelFromVortox = isNotBlank(agentModel);
        String llmProvider = firstNonBlank(modelFromVortox ? null : request.llmProvider(),
                agentProvider, defaultLlmProvider);
        String llmBaseUrl = firstNonBlank(modelFromVortox ? null : request.llmBaseUrl(),
                agentConfig != null ? (String) agentConfig.get("llmBaseUrl") : null,
                defaultLlmBaseUrl);
        String model = firstNonBlank(agentModel, request.model(), defaultModel);
        // A key that came with another server is for that server, not for the one used instead.
        boolean keyForAnotherServer = modelFromVortox && (isNotBlank(request.llmBaseUrl())
                || (isNotBlank(request.llmProvider())
                    && isOpenAiCompatible(request.llmProvider()) != isOpenAiCompatible(llmProvider)));
        String requestKey = keyForAnotherServer ? null : request.apiKey();
        if (keyForAnotherServer || (modelFromVortox && isNotBlank(request.model()) && !agentModel.equals(request.model()))) {
            log.info("Run {} asked for another model or provider ({}); using '{}' as set in Vortox",
                    runId, firstNonBlank(request.model(), request.llmProvider(), "own server"), agentModel);
        }
        String systemPrompt = resolveSystemPrompt(runId, request, agentConfig);

        // Explicit request value wins; otherwise defer to the linked agent's own cap (set from
        // Vortox, so it's controllable centrally per agent); otherwise a generous sidecar default.
        Integer maxIterations = request.maxIterations();
        if (maxIterations == null && agentConfig != null && agentConfig.get("maxIterations") instanceof Number n) {
            maxIterations = n.intValue();
        }
        if (maxIterations == null) maxIterations = 75;

        boolean openAiCompatible = isOpenAiCompatible(llmProvider);
        String apiKey;
        if (openAiCompatible) {
            if (completionsUrl(llmProvider, llmBaseUrl, llmCompletionsPath) == null) {
                // Used to fall through to Anthropic, sending the local key there.
                return Prepared.refused(errorResponse(runId, "No endpoint configured for the '"
                        + llmProvider + "' provider. Set the base URL on the linked agent in Vortox, "
                        + "or sidecar.llm.base-url (LLM_BASE_URL)."));
            }
            // The agent's key only when the agent itself is OpenAI-compatible: a request switching an
            // Anthropic agent to another provider must not carry that agent's Anthropic key along.
            String agentKey = agentConfig != null && isOpenAiCompatible(agentProvider)
                    ? (String) agentConfig.get("apiKey") : null;
            // May be blank: a local server (Ollama, LM Studio) often needs no credential.
            apiKey = firstNonBlank(requestKey, agentKey, defaultLlmApiKey);
        } else {
            apiKey = firstNonBlank(requestKey,
                    agentConfig != null ? (String) agentConfig.get("apiKey") : null,
                    resolveApiKey(null));
            if (apiKey == null || apiKey.isBlank()) {
                return Prepared.refused(errorResponse(runId, "No API key provided. Set ANTHROPIC_API_KEY, "
                        + "configure the platform key in Vortox, or link an agent to this SDK app."));
            }
        }

        // Skills: prefer explicit request list; fall back to agent's availableSkills from vortox.
        List<String> skillNames = request.skills();
        if ((skillNames == null || skillNames.isEmpty()) && agentConfig != null) {
            @SuppressWarnings("unchecked")
            List<String> agentSkills = (List<String>) agentConfig.get("availableSkills");
            if (agentSkills != null && !agentSkills.isEmpty()) skillNames = agentSkills;
        }

        // A tenant's private skills and its secrets are fetched on first sight of that tenant, so the
        // sidecar learns its tenants from traffic instead of having to enumerate them.
        String tenantCode = request.tenantCode();
        if (emptyToNull(tenantCode) == null && requireTenantCode) {
            // Attribution is not optional here: a run with no customer code is recorded against
            // nobody, so it silently disappears from usage, quotas and the per-customer switch.
            // Refusing is louder than a number that quietly under-reports.
            log.warn("Run {} refused: no customer code, and sidecar.require-tenant-code is on", runId);
            return Prepared.refused(errorResponse(runId, "No customer code was supplied. This assistant is configured "
                    + "to require one so every run can be attributed to a customer."));
        }
        if (emptyToNull(tenantCode) == null && vortoxGateway != null && agentConfig == null) {
            // Vortox answered a tenant's own key with its configuration, so that key needs no code.
            // With a pooled SDK key Vortox refuses every untenanted call, so the run will execute but
            // nothing about it is recorded. Worth saying once per run rather than leaving an empty
            // tracking screen as the only clue that the host application isn't sending its tenant.
            log.warn("Run {} has no tenant code — if this SDK key is pooled, skills, secrets and "
                    + "usage tracking will all be refused. The host application must send tenantCode.",
                    runId);
        }
        if (tenantCode != null && !tenantCode.isBlank() && skillSyncService != null) {
            skillSyncService.ensureTenantSynced(tenantCode);
        }

        List<SkillDefinition> activeSkills = skillRegistry.subsetFor(emptyToNull(tenantCode), skillNames);
        List<java.util.Map<String, Object>> toolDefs = new java.util.ArrayList<>(activeSkills.stream()
                .map(SkillDefinition::toToolDefinition)
                .toList());

        // The linked agent's MCP servers, as Vortox lists them (Vortox spec sidecarMcp). Only for a run
        // linked to an agent: Vortox would answer an unlinked one with nothing anyway. A skill keeps its
        // name over an MCP tool of the same name.
        McpToolCatalog.Tools mcp = McpToolCatalog.Tools.NONE;
        boolean linked = agentConfig != null && agentConfig.get("agentId") != null;
        if (linked && mcpToolCatalog != null) {
            mcp = mcpToolCatalog.forTenant(emptyToNull(tenantCode),
                    toolDefs.stream().map(d -> String.valueOf(d.get("name"))).toList());
            toolDefs.addAll(mcp.definitions());
        }

        // The executor is bound to this run's tenant, so nothing downstream — including ReactLoop —
        // can name a different one: ToolExecutor.execute has no tenant parameter. The gateway
        // executor wraps it, routing propose_new_skill / send_notification and the MCP tools to the
        // Vortox control plane and delegating skill tools to the tenant-bound executor locally.
        ToolExecutor tenantBound = scriptToolExecutor.forTenant(emptyToNull(tenantCode));
        ToolExecutor activeExecutor = vortoxGateway != null
                ? new GatewayToolExecutor(vortoxGateway, tenantBound, emptyToNull(tenantCode), mcp.routes())
                : tenantBound;

        log.info("Agent run {} — tenant={} surface={} task='{}' model={} provider={} skills={} mcpTools={} gateway={}",
                runId, tenantCode, firstNonBlank(request.surface(), "-"),
                truncate(request.task(), 80), model, llmProvider,
                activeSkills.stream().map(SkillDefinition::name).toList(),
                mcp.routes().keySet(),
                vortoxGateway != null ? "enabled" : "disabled");

        // The linked agent rather than the literal "sidecar-agent" this always reported, so runs in
        // Vortox attribute to the agent that actually handled them — per tenant, since a pooled
        // deployment resolves a different agent for each. Also what ReactLoop names in its log lines.
        String reportedAgentId = agentConfig != null && agentConfig.get("agentId") instanceof String a
                ? a : "sidecar-agent";

        if (announce && runReports != null) {
            runReports.started(runId, reportedAgentId, truncate(request.task(), 500), model,
                    emptyToNull(tenantCode));
        }

        AgentConfig.Builder configBuilder = AgentConfig.builder()
                .agentId(reportedAgentId)
                .apiKey(apiKey)
                .model(model)
                .maxIterations(maxIterations)
                .systemPrompt(systemPrompt)
                .tools(toolDefs)
                .toolExecutor(activeExecutor)
                // What the run's tools declare (requires_approval — wherever they were configured,
                // Vortox included), then the host's own gates for tools it builds in code.
                .toolGate(ToolApprovalGate.of(activeSkills, hostGates))
                .enableExecuteCommand(enableExecuteCommand)
                .activityListener(runReports != null
                        ? runReports.counting(listener, emptyToNull(tenantCode)) : listener);

        LlmClient llmClient = resolveLlmClient(llmProvider, llmBaseUrl);
        if (llmClient != null) {
            configBuilder.llmClient(llmClient);
        }

        if (gatewayMemoryStore != null) {
            configBuilder.memoryStore(gatewayMemoryStore);
        }
        return new Prepared(configBuilder.build(), tenantCode, null);
    }

    /**
     * The text a run hands back. A run that stops to ask the person something carries its question in
     * {@code clarificationQuestion()}, not in {@code response()}: reading only response/error dropped it,
     * and the chat widget showed "I couldn't generate a response" where the agent had asked, say, which
     * institution it meant. The question IS the reply — the person answers it in their next message.
     */
    static String replyOf(AgentResult result) {
        if (result.needsApproval()) return result.approvalRequest();
        if (result.needsClarification()) return result.clarificationQuestion();
        return result.response() != null ? result.response() : result.error();
    }

    /** Records the outcome and shapes the response; a run waiting for a person is kept to resume. */
    private AgentRunResponse finish(Prepared p, AgentRunRequest request, String runId, AgentResult result,
                                    long cacheWrite1hTokens) {
        String tenantCode = p.tenantCode();
        if (result.needsApproval()) {
            pendingApprovals.put(runId, new PendingApprovals.Pending(withApiKey(request, null),
                    result.approvalRequest(), result.conversationHistory(), result.approvalAssistantContent(),
                    result.approvalToolUseId(), System.currentTimeMillis()));
            log.info("Agent run {} — waiting for a person to approve a held call", runId);
        }

        if (runReports != null) {
            runReports.ended(runId, result.status().name(), replyOf(result),
                    new VortoxGateway.RunUsage(result.inputTokens(), result.outputTokens(),
                            result.cacheCreationTokens(), cacheWrite1hTokens, result.cacheReadTokens()),
                    emptyToNull(tenantCode));
        }

        List<AgentRunResponse.ToolCallDto> calls = result.toolCalls().stream()
                .map(tc -> new AgentRunResponse.ToolCallDto(tc.toolName(), tc.success(), tc.durationMs()))
                .toList();

        List<AgentRunResponse.ArtifactDto> artifacts =
                extractArtifacts(emptyToNull(tenantCode), result.toolCalls(), runId);

        return new AgentRunResponse(
                runId,
                result.status().name(),
                replyOf(result),
                calls,
                result.inputTokens(),
                result.outputTokens(),
                artifacts
        );
    }

    /** The same request with a different (or no) API key. */
    static AgentRunRequest withApiKey(AgentRunRequest r, String apiKey) {
        return new AgentRunRequest(r.task(), r.skills(), r.systemPrompt(), r.model(), r.maxIterations(),
                apiKey, r.llmProvider(), r.llmBaseUrl(), r.tenantCode(), r.surface(), r.runtimeInstructions());
    }

    /**
     * Reads back the bytes of any file written by a skill that declares {@code produces_artifact}
     * in its SKILL.md, using the path it reports (either in its input or its output, per that
     * declaration) — no extra skill/LLM round trip needed, and no sidecar code change needed to
     * support a new file-producing skill. The sidecar's local disk is ephemeral and not reachable
     * from outside this process, so the bytes are inlined here and the file is deleted immediately
     * after being read.
     * <p>
     * Deduplicated by (skill, path): a repeat write to the same path supersedes the earlier one — the
     * retry-overwrites-its-output case — while writes to <em>different</em> paths are treated as
     * different deliverables and all delivered. Keying on the skill alone, as this once did, meant a
     * general-purpose writer could only ever return one file per run: an agent that wrote a report and
     * then regenerated its companion data file silently delivered one and deleted the other.
     * <p>
     * The cost of that choice is that a skill which writes a uniquely-named file on every call — a
     * SQL export naming each result after a UUID, say — now surfaces each attempt rather than only
     * the last. That is the better failure: a reader offered two exports can pick one, whereas a
     * reader offered none has no recourse. Total files are capped by
     * {@link #MAX_ARTIFACTS_PER_RUN}, and anything dropped is logged by name rather than vanishing.
     */
    /* package-private for testability */
    List<AgentRunResponse.ArtifactDto> extractArtifacts(List<AgentResult.ToolCall> toolCalls, String runId) {
        return extractArtifacts(null, toolCalls, runId);
    }

    /**
     * As above, resolving each tool's {@code produces_artifact} declaration as the run's tenant sees
     * it — a tenant overriding a shared skill may declare a different artifact field, and the
     * declaration that governs is the body that actually ran.
     */
    /* package-private for testability */
    List<AgentRunResponse.ArtifactDto> extractArtifacts(String tenantCode,
                                                        List<AgentResult.ToolCall> toolCalls, String runId) {
        // Keyed by tool AND path, so a skill called several times for several different files
        // delivers all of them.
        //
        // This used to key on the tool alone, keeping only that skill's last call. That is right for
        // a skill whose every call writes a file as a side effect — an agent refining a query
        // shouldn't hand the user each failed attempt — but wrong for a general-purpose writer, where
        // separate calls are separate deliverables. An agent that wrote a report and then regenerated
        // its companion data file delivered only whichever it happened to write last, and the other
        // was deleted from disk: the user was told about a file they could not obtain.
        //
        // A repeat write to the SAME path is still a supersede, which preserves the original intent
        // for retries that overwrite their output.
        java.util.Map<String, String> keptPaths = new java.util.LinkedHashMap<>();
        for (AgentResult.ToolCall tc : toolCalls) {
            if (!tc.success()) continue;
            SkillDefinition.ProducesArtifact declaration = skillRegistry.findFor(tenantCode, tc.toolName())
                    .map(SkillDefinition::producesArtifact)
                    .orElse(null);
            if (declaration == null) continue;

            String pathStr = declaration.isInputSourced()
                    ? asString(tc.input() != null ? tc.input().get(declaration.pathField()) : null)
                    : jsonStringField(tc.output(), declaration.pathField());
            if (pathStr == null || pathStr.isBlank()) continue;

            // NUL joins the two halves of the key because it is the one byte that cannot appear in
            // either a tool name or a path, so no pair of (tool, path) can collide with another.
            // Written as the escape rather than as a raw NUL byte in the source, which is how it was
            // — one unprintable byte made this whole file binary to git, so every change to the agent
            // loop showed up as "Bin 24470 -> 25082 bytes" with no reviewable diff.
            keptPaths.put(tc.toolName() + "\0" + pathStr, pathStr);
        }

        // A run that produced an implausible number of files is more likely looping than delivering.
        // Truncate, but never silently: a dropped file the user was told about is exactly the failure
        // this method just stopped causing.
        // Every path is confined to this run's own workspace before it is read or deleted. The raw
        // values above come from a skill's output or from the model-supplied tool input, so without
        // this the two loops below are an arbitrary file read and an arbitrary file delete — see
        // ScriptToolExecutor.resolveDeliverablePath. Anything that escapes is dropped and logged
        // there, and simply does not become an artifact.
        List<Path> paths = keptPaths.values().stream()
                .map(raw -> scriptToolExecutor.resolveDeliverablePath(tenantCode, runId, raw))
                .flatMap(java.util.Optional::stream)
                .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));

        if (paths.size() > MAX_ARTIFACTS_PER_RUN) {
            List<Path> dropped = paths.subList(MAX_ARTIFACTS_PER_RUN, paths.size());
            log.warn("Run {}: produced {} artifacts, keeping the first {}. Not delivered: {}",
                    runId, paths.size(), MAX_ARTIFACTS_PER_RUN, dropped);
            for (Path extra : dropped) {
                try {
                    Files.deleteIfExists(extra);
                } catch (Exception e) {
                    log.warn("Run {}: failed to clean up undelivered artifact '{}': {}",
                            runId, extra, e.getMessage());
                }
            }
            paths = new java.util.ArrayList<>(paths.subList(0, MAX_ARTIFACTS_PER_RUN));
        }

        List<AgentRunResponse.ArtifactDto> artifacts = new java.util.ArrayList<>();
        for (Path path : paths) {
            try {
                if (!Files.isRegularFile(path)) continue;

                long size = Files.size(path);
                if (size > MAX_ARTIFACT_BYTES) {
                    log.warn("Run {}: skipping artifact '{}' — {} bytes exceeds cap of {}",
                            runId, path, size, MAX_ARTIFACT_BYTES);
                    continue;
                }

                byte[] bytes = Files.readAllBytes(path);
                String mimeType = firstNonBlank(Files.probeContentType(path), "application/octet-stream");
                String filename = path.getFileName().toString();

                artifacts.add(new AgentRunResponse.ArtifactDto(
                        filename, mimeType, bytes.length, Base64.getEncoder().encodeToString(bytes)));

                Files.deleteIfExists(path);
            } catch (Exception e) {
                log.warn("Run {}: failed to read artifact at '{}': {}", runId, path, e.getMessage());
            }
        }
        return artifacts;
    }

    private static String asString(Object v) {
        return v instanceof String s ? s : null;
    }

    /** Parses {@code json} as an object and returns the string value at {@code key}, or null on any failure. */
    private String jsonStringField(String json, String key) {
        if (json == null || json.isBlank()) return null;
        try {
            java.util.Map<?, ?> parsed = objectMapper.readValue(json, java.util.Map.class);
            return asString(parsed.get(key));
        } catch (Exception e) {
            return null;
        }
    }

    private String resolveApiKey(String requestKey) {
        if (requestKey != null && !requestKey.isBlank()) return requestKey;
        if (anthropicKeyRefreshService != null) {
            String vortoxKey = anthropicKeyRefreshService.getKey();
            if (vortoxKey != null && !vortoxKey.isBlank()) return vortoxKey;
        }
        return envApiKey;
    }

    /** Normalises a blank tenant code to null, so "no tenant" has exactly one representation. */
    private static String emptyToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    /**
     * Decides which system prompt a run gets, and appends this turn's runtime instructions to it.
     *
     * <p>Two rules, both about ownership. A run linked to a Vortox agent uses <em>that agent's</em>
     * prompt: the chat endpoint is reachable by anything able to post to the host application's
     * proxy, so honouring a caller-supplied persona there would let any such caller redefine the
     * agent — including the parts of the prompt that constrain it. Runs with no linked agent keep
     * the override, because there is no configuration to defend and embedded SDK callers rely on it.
     *
     * <p>Runtime instructions — the page actions available, the host page's structure — are appended
     * to whichever prompt won, never merged into the choice. Building both in one string, as the
     * chat endpoint used to, made every turn carrying page actions look like a caller-supplied
     * persona and silently displaced the configured one.
     *
     * <p>Package-private so the rule can be tested on its own: reaching it through {@code run()}
     * would mean standing up an LLM call to observe a decision made before the loop starts.
     */
    static String resolveSystemPrompt(String runId, AgentRunRequest request,
                                      java.util.Map<String, Object> agentConfig) {
        boolean linkedToVortoxAgent = agentConfig != null && agentConfig.get("agentId") != null;
        String configuredPrompt = agentConfig != null ? (String) agentConfig.get("systemPrompt") : null;

        if (linkedToVortoxAgent && isNotBlank(request.systemPrompt())) {
            log.warn("Run {} supplied a systemPrompt; ignoring it — agent '{}' owns the prompt for "
                    + "this run.", runId, agentConfig.get("agentId"));
        }

        String basePrompt = linkedToVortoxAgent
                ? firstNonBlank(configuredPrompt, DEFAULT_SYSTEM_PROMPT)
                : firstNonBlank(request.systemPrompt(), configuredPrompt, DEFAULT_SYSTEM_PROMPT);

        return isNotBlank(request.runtimeInstructions())
                ? basePrompt + "\n" + request.runtimeInstructions()
                : basePrompt;
    }

    private static boolean isNotBlank(String s) {
        return s != null && !s.isBlank();
    }

    /** Returns the first non-null, non-blank string from the candidates, or null if none. */
    private static String firstNonBlank(String... candidates) {
        for (String s : candidates) {
            if (s != null && !s.isBlank()) return s;
        }
        return null;
    }

    /**
     * The client for a run: OpenAI-compatible for those providers, Anthropic at
     * {@code sidecar.anthropic-base-url} when that is set, otherwise null (ReactLoop then uses the
     * stock AnthropicClient against api.anthropic.com).
     */
    LlmClient resolveLlmClient(String llmProvider, String llmBaseUrl) {
        if (isOpenAiCompatible(llmProvider)) {
            String url = completionsUrl(llmProvider, llmBaseUrl, llmCompletionsPath);
            return url == null ? null : OpenAiCompatibleLlmClient.forEndpoint(objectMapper, defaultMaxTokens, url);
        }
        if (isNotBlank(anthropicBaseUrl)) {
            return new AnthropicClient(objectMapper, defaultModel, defaultMaxTokens,
                    AnthropicClient.messagesUrl(anthropicBaseUrl));
        }
        return null;
    }

    /** {@code local} (Vortox's word for an OpenAI-compatible agent), {@code openai} or {@code openai-compatible}. */
    static boolean isOpenAiCompatible(String provider) {
        if (provider == null) return false;
        String p = provider.trim().toLowerCase(java.util.Locale.ROOT);
        return p.equals("local") || p.equals("openai") || p.equals("openai-compatible");
    }

    /**
     * The chat-completions URL for an OpenAI-compatible run, or null when there is none to use.
     *
     * <ul>
     *   <li>A base URL already ending in {@code /chat/completions} is used as it is, so one agent can
     *       point at {@code http://ollama:11434/v1/chat/completions} and another at the ELCA gateway
     *       without a sidecar-wide setting.</li>
     *   <li>Otherwise {@code completionsPath} is appended, or when blank {@code /v1/chat/completions}
     *       for {@code openai} and {@code /api/chat/completions} (the ELCA gateway, the historical
     *       default) for anything else.</li>
     *   <li>No base URL: OpenAI's own endpoint for {@code openai}, null otherwise.</li>
     * </ul>
     */
    static String completionsUrl(String provider, String baseUrl, String completionsPath) {
        boolean openAi = "openai".equalsIgnoreCase(provider == null ? null : provider.trim());
        if (!isNotBlank(baseUrl)) return openAi ? OPENAI_COMPLETIONS_URL : null;
        String path = isNotBlank(completionsPath) ? completionsPath
                : openAi ? "/v1/chat/completions" : "/api/chat/completions";
        return OpenAiCompatibleLlmClient.resolveCompletionsUrl(baseUrl, path);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static AgentRunResponse errorResponse(String runId, String message) {
        return new AgentRunResponse(runId, "FAILED", message, List.of(), 0, 0, List.of());
    }
}
