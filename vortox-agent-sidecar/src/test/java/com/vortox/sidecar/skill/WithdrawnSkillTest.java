package com.vortox.sidecar.skill;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.vortox.agent.gateway.VortoxGateway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/** A shared tool Vortox stops delivering leaves the sidecar; it used to stay callable (found 2026-12-29). */
class WithdrawnSkillTest {

    /** Tenant code ("" for none) → what Vortox delivers to it; absent = it answers 502. */
    private final Map<String, List<String>> delivers = new ConcurrentHashMap<>();
    private HttpServer server;
    private SkillRegistry registry;
    private VortoxSkillSyncService sync;
    private Path skills;

    @BeforeEach
    void setUp(@TempDir Path tmp) throws Exception {
        skills = tmp.resolve("skills");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String code = ex.getRequestHeaders().getFirst("X-Vortox-Tenant-Code");
            List<String> names = delivers.get(code == null ? "" : code);
            byte[] out = names == null ? new byte[]{'x'} : new ObjectMapper().writeValueAsBytes(names.stream()
                    .map(n -> Map.of("name", n, "content", md(n), "shared", true)).toList());
            ex.sendResponseHeaders(names == null ? 502 : 200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        start("");
    }

    @AfterEach void tearDown() { server.stop(0); }

    private void start(String tenantCodes) {
        registry = new SkillRegistry();
        ReflectionTestUtils.setField(registry, "skillsPath", skills.toString());
        ReflectionTestUtils.setField(registry, "vortoxBackendUrl", "http://vortox");
        registry.load();
        sync = new VortoxSkillSyncService(new VortoxGateway(
                "http://127.0.0.1:" + server.getAddress().getPort(), "vsk_x", "i1"), registry, new SkillEnvStore());
        ReflectionTestUtils.setField(sync, "apiKey", "vsk_x");
        ReflectionTestUtils.setField(sync, "tenantCodesRaw", tenantCodes);
    }

    private static String md(String name) {
        return "name: " + name + "\nlanguage: python\nimplementation: |\n  print('x')\n";
    }

    private List<String> offered() {
        return registry.allFor(null).stream().map(SkillDefinition::name).sorted().toList();
    }

    @Test
    void aWithdrawnToolIsGoneAtTheNextSyncAndAfterARestart() {
        delivers.put("", List.of("a", "b"));
        sync.syncOnSchedule();
        assertThat(offered()).containsExactly("a", "b");

        delivers.put("", List.of("a"));
        sync.syncOnSchedule();
        assertThat(offered()).containsExactly("a");
        assertThat(registry.find("b")).isEmpty();
        assertThat(skills.resolve("b")).doesNotExist();
        start("");
        assertThat(offered()).containsExactly("a");
    }

    @Test
    void aFailedSyncRemovesNothing() {
        delivers.put("", List.of("a", "b"));
        sync.syncOnSchedule();
        delivers.clear();
        sync.syncOnSchedule();
        assertThat(offered()).containsExactly("a", "b");
    }

    @Test
    void aToolPutThereByHandAndOtherFilesStay() throws Exception {
        delivers.put("", List.of("a", "b"));
        sync.syncOnSchedule();
        registry.save("mine", md("mine"));
        Files.writeString(skills.resolve("b").resolve("notes.txt"), "keep");

        delivers.put("", List.of("a"));
        sync.syncOnSchedule();
        assertThat(skills.resolve("mine").resolve("SKILL.md")).exists();
        assertThat(skills.resolve("b").resolve("notes.txt")).exists();
        assertThat(offered()).containsExactly("a");
    }

    @Test
    void aToolAnotherCustomerStillGetsStays() {
        delivers.put("", List.of("a"));
        delivers.put("CUBE", List.of("a", "b"));
        start("CUBE");
        sync.syncOnSchedule();
        sync.syncOnSchedule();
        assertThat(offered()).containsExactly("a", "b");

        delivers.put("CUBE", List.of("a"));
        sync.syncOnSchedule();
        assertThat(offered()).containsExactly("a");
    }

    @Test
    void nothingIsRemovedUntilEveryCustomerSyncedOnce() {
        delivers.put("", List.of("a", "b"));
        sync.syncOnSchedule();
        start("CUBE");
        delivers.put("", List.of("a"));   // CUBE answers 502
        sync.syncOnSchedule();
        assertThat(offered()).containsExactly("a", "b");
    }
}
