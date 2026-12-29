package com.vortox.sidecar.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vortox.agent.AgentResult;
import com.vortox.agent.gateway.VortoxGateway;
import com.vortox.agent.spi.ActivityListener;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reports every run and what it used to Vortox, and keeps each report until Vortox has it.
 *
 * <p>A report used to be sent once: with Vortox away at that moment, the run's tokens and cost were
 * lost. Reports now wait in order, in memory and on disk ({@code sidecar.run-reports-path}), and are
 * sent again until accepted or {@link #KEEP} old. Each carries an id, so one that arrives twice is
 * counted once. Sending happens on its own thread: a Vortox that hangs no longer holds up the answer.
 *
 * <p>What a run has used so far is also kept on disk while it runs. If the sidecar stops in the middle,
 * the next start reports it. The files hold numbers and ids only, never the question or the answer:
 * tool scripts of every tenant run in this container.
 */
@Service
@ConditionalOnProperty(name = "vortox.backend.url")
public class RunReportService {

    private static final Logger log = LoggerFactory.getLogger(RunReportService.class);

    static final Duration KEEP = Duration.ofDays(7);
    static final int MAX_WAITING = 10_000;
    /** Past this many waiting reports only the figures are kept in memory, not the texts. */
    private static final int MAX_WITH_TEXT = 500;
    private static final long FIRST_RETRY_MS = 5_000;
    private static final long LAST_RETRY_MS = 60_000;
    private static final String CUT_OFF = "The sidecar stopped before this run finished.";

    /** One report: {@code path} below /runs ("" = the run started). */
    record Report(String id, String runId, String path, String tenantCode, long createdAt, Map<String, Object> body) {
        Report withoutText() {
            Map<String, Object> b = new HashMap<>(body);
            b.remove("task");
            b.remove("result");
            return new Report(id, runId, path, tenantCode, createdAt, b);
        }
    }

    /** What a run under way has used so far; becomes a report if the run never gets to report itself. */
    record Running(String reportId, String runId, String tenantCode, long input, long output,
                   long cacheWrite, long cacheRead) {
        Running plus(ActivityListener.CallUsage u) {
            return new Running(reportId, runId, tenantCode, input + u.inputTokens(), output + u.outputTokens(),
                    cacheWrite + u.cacheCreationTokens(), cacheRead + u.cacheReadTokens());
        }

        /** The engine writes one-hour cache entries, so all of the cache writes are priced as such. */
        VortoxGateway.RunUsage usage() {
            return new VortoxGateway.RunUsage(input, output, cacheWrite, cacheWrite, cacheRead);
        }
    }

    private final VortoxGateway gateway;
    private final ObjectMapper json = new ObjectMapper();
    private Path dir;
    private FileChannel lock;

    /** Waiting reports in the order they were made; also the monitor for this and {@link #seq}. */
    private final TreeMap<String, Report> waiting = new TreeMap<>();
    private long seq;
    private final Map<String, Running> running = new ConcurrentHashMap<>();
    private volatile boolean stopping;
    private boolean failing;
    private Thread sender;

    public RunReportService(VortoxGateway gateway, @Value("${sidecar.run-reports-path:/app/run-reports}") String path) {
        this.gateway = gateway;
        this.dir = Path.of(path);
    }

    @PostConstruct
    void start() {
        open();
        sender = new Thread(this::sendLoop, "run-reports");
        sender.setDaemon(true);
        sender.start();
    }

    // ── What the runs tell us ─────────────────────────────────────────────────

    public void started(String runId, String agentId, String task, String model, String tenantCode) {
        Map<String, Object> body = new HashMap<>();
        body.put("runId", runId);
        body.put("agentId", agentId);
        body.put("instanceId", gateway.getInstanceId());
        body.put("task", task != null ? task : "");
        body.put("model", model != null ? model : "");
        body.put("startedAt", Instant.now().toString());
        add(runId, "", tenantCode, body);
    }

    /** Passes everything on to {@code listener} and adds up what the run uses. */
    public ActivityListener counting(ActivityListener listener, String tenantCode) {
        return new ActivityListener() {
            @Override public void onIteration(String r, int i, int max, String d) { listener.onIteration(r, i, max, d); }
            @Override public void onTokens(String r, int i, int in, int out) { listener.onTokens(r, i, in, out); }
            @Override public void onToolCall(String r, String t, Map<String, Object> p) { listener.onToolCall(r, t, p); }
            @Override public void onToolResult(String r, String t, boolean ok, long ms) { listener.onToolResult(r, t, ok, ms); }
            @Override public void onComplete(String r, AgentResult result) { listener.onComplete(r, result); }
            @Override public void onError(String r, String d) { listener.onError(r, d); }
            @Override public void onCallUsage(String r, int i, CallUsage usage) {
                used(r, tenantCode, usage);
                listener.onCallUsage(r, i, usage);
            }
        };
    }

    private void used(String runId, String tenantCode, ActivityListener.CallUsage usage) {
        if (stopping) return;
        Running now = running.merge(runId,
                new Running(UUID.randomUUID().toString(), runId, tenantCode, 0, 0, 0, 0).plus(usage),
                (before, ignored) -> before.plus(usage));
        write(runningFile(runId), now);
    }

    /** The run (or this stretch of it) ended. */
    public void ended(String runId, String status, String result, VortoxGateway.RunUsage usage, String tenantCode) {
        Running r = running.remove(runId);
        if (r == null && stopping) return;   // already reported as cut off
        end(r != null ? r.reportId() : UUID.randomUUID().toString(), runId, status, result, usage, tenantCode);
    }

    /** The run failed in a way that gave no result: what it used until then is still reported. */
    public void failed(String runId, String why, String tenantCode) {
        Running r = running.remove(runId);
        if (r == null && stopping) return;
        end(r != null ? r.reportId() : UUID.randomUUID().toString(), runId, "ERROR", why,
                r != null ? r.usage() : new VortoxGateway.RunUsage(0, 0, 0, 0, 0), tenantCode);
    }

    private void end(String reportId, String runId, String status, String result, VortoxGateway.RunUsage usage,
                     String tenantCode) {
        Map<String, Object> body = new HashMap<>();
        body.put("reportId", reportId);
        body.put("status", status);
        if (result != null) body.put("result", result);
        body.put("inputTokens", usage.inputTokens());
        body.put("outputTokens", usage.outputTokens());
        body.put("cacheCreationTokens", usage.cacheWriteTokens());
        body.put("cacheCreation1hTokens", usage.cacheWrite1hTokens());
        body.put("cacheReadTokens", usage.cacheReadTokens());
        body.put("completedAt", Instant.now().toString());
        add(runId, "/" + runId, tenantCode, body);
        // After the report is on disk: stopping in between leaves both, with one id, counted once.
        delete(runningFile(runId));
    }

    private void add(String runId, String path, String tenantCode, Map<String, Object> body) {
        synchronized (waiting) {
            long now = System.currentTimeMillis();
            String id = String.format("%014d-%06d-%s", now, seq++ % 1_000_000, UUID.randomUUID().toString().substring(0, 8));
            Report report = new Report(id, runId, path, tenantCode, now, body);
            write(file(report), report.withoutText());
            waiting.put(id, waiting.size() < MAX_WITH_TEXT ? report : report.withoutText());
            if (waiting.size() > MAX_WAITING) giveUp(waiting.firstEntry().getValue(), "too many are waiting");
            waiting.notifyAll();
        }
    }

    // ── Sending ───────────────────────────────────────────────────────────────

    private void sendLoop() {
        long retry = FIRST_RETRY_MS;
        try {
            while (!stopping) {
                synchronized (waiting) {
                    while (waiting.isEmpty() && !stopping) waiting.wait();
                }
                if (sendWaiting()) {
                    retry = FIRST_RETRY_MS;
                } else {
                    Thread.sleep(retry);
                    retry = Math.min(LAST_RETRY_MS, retry * 2);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * One pass over the waiting reports, oldest first. No answer, or a proxy saying Vortox is away, ends
     * the pass. Any other refusal holds back that run only (its later reports need the earlier ones).
     *
     * @return whether nothing had to be left for later
     */
    boolean sendWaiting() throws InterruptedException {
        List<Report> pass;
        synchronized (waiting) {
            pass = new ArrayList<>(waiting.values());
        }
        Set<String> heldBack = new HashSet<>();
        String problem = null;
        for (Report r : pass) {
            if (System.currentTimeMillis() - r.createdAt() > KEEP.toMillis()) {
                giveUp(r, "it is older than " + KEEP.toDays() + " days");
                continue;
            }
            if (heldBack.contains(r.runId())) continue;
            int status;
            try {
                status = gateway.sendRunReport(r.path(), r.body(), r.tenantCode());
            } catch (IOException e) {
                problem = String.valueOf(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                break;
            }
            if (status >= 200 && status < 300) {
                remove(r);
            } else if (status == 400) {
                giveUp(r, "Vortox cannot read it (HTTP 400)");
            } else {
                problem = "HTTP " + status;
                if (status >= 502 && status <= 504) break;
                heldBack.add(r.runId());
            }
        }
        int left;
        synchronized (waiting) {
            left = waiting.size();
        }
        if (problem != null && !failing) {
            log.warn("Vortox did not take {} run report(s) yet ({}). They are kept and sent again.", left, problem);
        } else if (problem == null && failing) {
            log.info("Vortox has all waiting run reports again.");
        }
        failing = problem != null;
        return problem == null;
    }

    private void giveUp(Report r, String why) {
        log.error("Run {} report dropped, {}: tenant={} {}", r.runId(), why, r.tenantCode(), r.withoutText().body());
        remove(r);
    }

    private void remove(Report r) {
        synchronized (waiting) {
            waiting.remove(r.id());
        }
        delete(file(r));
    }

    int waiting() {
        synchronized (waiting) {
            return waiting.size();
        }
    }

    // ── Stopping and starting again ───────────────────────────────────────────

    /** Reports the runs being cut off and gives what waits one last, short try; the files keep the rest. */
    @PreDestroy
    void stop() throws InterruptedException {
        stopping = true;
        for (String runId : List.copyOf(running.keySet())) {
            Running r = running.remove(runId);
            if (r != null) end(r.reportId(), runId, "ERROR", CUT_OFF, r.usage(), r.tenantCode());
        }
        if (sender != null) {
            sender.interrupt();
            sender.join(1_000);
        }
        Thread last = new Thread(() -> {
            try {
                sendWaiting();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "run-reports-last");
        last.setDaemon(true);
        last.start();
        last.join(5_000);
        try {
            if (lock != null) lock.close();
        } catch (IOException ignored) {
            // the process is ending
        }
    }

    /** Takes over the folder and what an earlier start left in it; without a usable one, memory only. */
    private void open() {
        try {
            Files.createDirectories(dir);
            lock = FileChannel.open(dir.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            if (lock.tryLock() == null) throw new IOException("another sidecar uses it");
        } catch (IOException | OverlappingFileLockException e) {
            log.warn("Run reports are kept in memory only, {} cannot be used: {}", dir, e.toString());
            dir = null;
            return;
        }
        try (var files = Files.list(dir)) {
            for (Path f : files.sorted().toList()) {
                String name = f.getFileName().toString();
                try {
                    if (name.startsWith("report-") && name.endsWith(".json")) {
                        Report r = json.readValue(f.toFile(), Report.class);
                        waiting.put(r.id(), r);
                    } else if (name.startsWith("running-") && name.endsWith(".json")) {
                        Running r = json.readValue(f.toFile(), Running.class);
                        end(r.reportId(), r.runId(), "ERROR", CUT_OFF, r.usage(), r.tenantCode());
                    }
                } catch (IOException e) {
                    log.warn("Run report {} cannot be read and is left there: {}", f, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("Run reports left in {} could not be listed: {}", dir, e.getMessage());
        }
        if (!waiting.isEmpty()) log.info("{} run report(s) from before the restart are waiting", waiting.size());
    }

    private Path file(Report r) {
        return dir == null ? null : dir.resolve("report-" + r.id() + ".json");
    }

    private Path runningFile(String runId) {
        // The id can come from a caller: only its safe characters reach the file name.
        return dir == null ? null : dir.resolve("running-" + runId.replaceAll("[^A-Za-z0-9-]", "_") + ".json");
    }

    private void write(Path file, Object value) {
        if (file == null) return;
        try {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            json.writeValue(tmp.toFile(), value);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.warn("Run report {} could not be written, it is kept in memory only: {}", file, e.getMessage());
        }
    }

    private static void delete(Path file) {
        if (file == null) return;
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("Run report {} could not be deleted: {}", file, e.getMessage());
        }
    }
}
