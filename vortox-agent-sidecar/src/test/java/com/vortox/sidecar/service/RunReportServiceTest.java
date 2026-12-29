package com.vortox.sidecar.service;

import com.vortox.agent.gateway.VortoxGateway.RunUsage;
import com.vortox.agent.spi.ActivityListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** What a run used reaches Vortox even when Vortox, or the sidecar, was away when it ended. */
class RunReportServiceTest {

    @TempDir Path dir;
    private FakeVortox vortox;
    private final List<RunReportService> opened = new ArrayList<>();

    @BeforeEach void setUp() throws IOException { vortox = new FakeVortox(); }

    @AfterEach void tearDown() {
        opened.forEach(this::crash);
        vortox.close();
    }

    /** The service without its sending thread: the tests make each pass themselves. */
    private RunReportService service() {
        RunReportService s = new RunReportService(vortox.gateway(), dir.toString());
        ReflectionTestUtils.invokeMethod(s, "open");
        opened.add(s);
        return s;
    }

    /** Ends the process as a crash would: nothing is flushed, only the folder's lock goes. */
    private void crash(RunReportService s) {
        try {
            var lock = (java.nio.channels.FileChannel) ReflectionTestUtils.getField(s, "lock");
            if (lock != null) lock.close();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private void run(RunReportService s, String id) {
        s.started(id, "dave", "the question", "claude-opus-5", "CUBE");
        s.ended(id, "SUCCESS", "the answer", new RunUsage(4, 200, 9000, 9000, 30000), "CUBE");
    }

    private List<String> files() throws IOException {
        try (var f = Files.list(dir)) {
            return f.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".json")).toList();
        }
    }

    @Test
    void anOutageDelaysAReportAndLosesNothing() throws Exception {
        RunReportService s = service();
        for (int outage : new int[]{0, 502, 500, 429, 403}) {
            vortox.status = outage;
            run(s, "run-" + outage);
            assertThat(s.sendWaiting()).as("HTTP %s", outage).isFalse();
        }
        assertThat(vortox.accepted).isEmpty();
        assertThat(s.waiting()).isEqualTo(10);

        vortox.status = 200;
        assertThat(s.sendWaiting()).isTrue();

        assertThat(vortox.accepted).hasSize(10);
        FakeVortox.Call start = vortox.accepted.get(0), end = vortox.accepted.get(1);
        assertThat(start.method() + start.path()).isEqualTo("POST/api/sdk/v1/runs");
        assertThat(start.body()).containsEntry("task", "the question").containsKey("startedAt");
        assertThat(end.method() + end.path()).isEqualTo("PUT/api/sdk/v1/runs/run-0");
        assertThat(end.tenant()).isEqualTo("CUBE");
        assertThat(end.body()).containsEntry("result", "the answer").containsEntry("outputTokens", 200)
                .containsEntry("cacheReadTokens", 30000).containsKeys("reportId", "completedAt");
        assertThat(s.waiting()).isZero();
        assertThat(files()).isEmpty();
    }

    @Test
    void reportsSurviveARestartWithoutTheirTexts() throws Exception {
        vortox.status = 502;
        RunReportService before = service();
        run(before, "run-1");
        before.sendWaiting();
        for (String f : files()) {
            assertThat(Files.readString(dir.resolve(f))).doesNotContain("the question", "the answer");
        }
        crash(before);

        vortox.status = 200;
        RunReportService after = service();
        assertThat(after.sendWaiting()).isTrue();

        assertThat(vortox.accepted).hasSize(2);
        assertThat(vortox.accepted.get(1).body()).containsEntry("cacheCreationTokens", 9000);
        assertThat(files()).isEmpty();
    }

    @Test
    void aRunCutOffByACrashReportsWhatItHadUsed() throws Exception {
        RunReportService before = service();
        before.started("run-1", "dave", "q", "m", "CUBE");
        ActivityListener counting = before.counting(ActivityListener.NOOP, "CUBE");
        counting.onCallUsage("run-1", 1, new ActivityListener.CallUsage(10, 20, 300, 400, 5, 6, 0, 0));
        counting.onCallUsage("run-1", 2, new ActivityListener.CallUsage(1, 2, 3, 4, 5, 6, 0, 0));
        crash(before);

        service().sendWaiting();

        assertThat(vortox.accepted).hasSize(2);
        assertThat(vortox.accepted.get(1).body()).containsEntry("status", "ERROR")
                .containsEntry("inputTokens", 11).containsEntry("outputTokens", 22)
                .containsEntry("cacheCreationTokens", 303).containsEntry("cacheReadTokens", 404);
        assertThat(files()).isEmpty();
    }

    @Test
    void stoppingReportsTheRunOnceEvenIfItsThreadStillEnds() throws Exception {
        RunReportService s = service();
        s.counting(ActivityListener.NOOP, null)
                .onCallUsage("run-1", 1, new ActivityListener.CallUsage(10, 20, 0, 0, 5, 6, 0, 0));
        s.stop();
        s.ended("run-1", "ERROR", "interrupted", new RunUsage(10, 20, 0, 0, 0), null);
        s.sendWaiting();

        assertThat(vortox.accepted).hasSize(1);
        assertThat(vortox.accepted.get(0).body()).containsEntry("inputTokens", 10);
    }

    @Test
    void aRunThatThrowsStillReportsItsUsage() throws Exception {
        RunReportService s = service();
        s.counting(ActivityListener.NOOP, null)
                .onCallUsage("run-1", 1, new ActivityListener.CallUsage(10, 20, 0, 0, 5, 6, 0, 0));
        s.failed("run-1", "Internal error", null);
        s.sendWaiting();

        assertThat(vortox.accepted.get(0).body()).containsEntry("status", "ERROR").containsEntry("outputTokens", 20);
    }

    @Test
    void aSecondSidecarOnTheSameFolderKeepsToMemory() throws Exception {
        vortox.status = 502;
        RunReportService first = service();
        run(first, "run-1");
        RunReportService second = service();
        assertThat(second.waiting()).isZero();
        run(second, "run-2");
        assertThat(files()).hasSize(2);
        vortox.status = 200;
        assertThat(second.sendWaiting()).isTrue();
        assertThat(vortox.accepted).hasSize(2);
    }

    @Test
    void theSendingThreadDoesItAlone() throws Exception {
        RunReportService s = new RunReportService(vortox.gateway(), dir.toString());
        opened.add(s);
        s.start();
        run(s, "run-1");
        for (int i = 0; i < 100 && vortox.accepted.size() < 2; i++) Thread.sleep(50);
        assertThat(vortox.accepted).hasSize(2);
        s.stop();
    }
}
