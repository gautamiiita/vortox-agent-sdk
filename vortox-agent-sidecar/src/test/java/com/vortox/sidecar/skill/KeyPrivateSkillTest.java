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

/**
 * The private tools of the company a key belongs to reach a sidecar that uses no customer codes. They
 * were dropped with a line in the log, and the agent ran without them (found 2026-12-31).
 */
class KeyPrivateSkillTest {

    /** Customer code ("" for none) → the private tools Vortox delivers; everyone also gets "shared". */
    private final Map<String, List<String>> privates = new ConcurrentHashMap<>();
    private HttpServer server;
    private Path skills;
    private SkillRegistry registry;
    private SkillEnvStore env;
    private VortoxSkillSyncService sync;

    @BeforeEach
    void setUp(@TempDir Path tmp) throws Exception {
        skills = tmp.resolve("skills");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String code = ex.getRequestHeaders().getFirst("X-Vortox-Tenant-Code");
            List<Map<String, Object>> out = new java.util.ArrayList<>();
            out.add(Map.of("name", "shared", "content", md("shared", "all"), "shared", true));
            for (String n : privates.getOrDefault(code == null ? "" : code, List.of())) {
                out.add(Map.of("name", n, "content", md(n, "own"), "shared", false, "envVars", Map.of("DB", "secret")));
            }
            byte[] body = new ObjectMapper().writeValueAsBytes(out);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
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
        env = new SkillEnvStore();
        sync = new VortoxSkillSyncService(new VortoxGateway(
                "http://127.0.0.1:" + server.getAddress().getPort(), "vsk_x", "i1"), registry, env);
        ReflectionTestUtils.setField(sync, "apiKey", "vsk_x");
        ReflectionTestUtils.setField(sync, "tenantCodesRaw", tenantCodes);
    }

    private static String md(String name, String text) {
        return "name: " + name + "\nlanguage: python\nimplementation: |\n  print('" + text + "')\n";
    }

    private List<String> offered(String code) {
        return registry.allFor(code).stream().map(SkillDefinition::name).sorted().toList();
    }

    @Test
    void theyAreOfferedWithTheirSecrets() {
        privates.put("", List.of("oracle"));
        sync.syncOnSchedule();
        assertThat(offered(null)).containsExactly("oracle", "shared");
        assertThat(registry.subsetFor("", List.of("oracle"))).hasSize(1);
        assertThat(registry.find("oracle")).isPresent();
        assertThat(registry.isVortoxManaged(null, "oracle")).isTrue();
        assertThat(env.get(null, "oracle")).containsEntry("DB", "secret");
    }

    @Test
    void aCustomerCodeDoesNotGetThem() {
        privates.put("", List.of("oracle"));
        privates.put("CUBE", List.of("cube_only"));
        start("CUBE");
        sync.syncOnSchedule();
        assertThat(offered(null)).containsExactly("oracle", "shared");
        assertThat(offered("CUBE")).containsExactly("cube_only", "shared");
        assertThat(offered("_key")).containsExactly("shared");
    }

    @Test
    void theyOutliveARestartAndGoWhenWithdrawn() {
        privates.put("", List.of("oracle", "studio"));
        sync.syncOnSchedule();
        start("");
        assertThat(offered(null)).containsExactly("oracle", "shared", "studio");

        privates.put("", List.of("oracle"));
        sync.syncOnSchedule();
        assertThat(offered(null)).containsExactly("oracle", "shared");
        try (var files = Files.walk(skills)) {
            assertThat(files.map(p -> p.getFileName().toString())).doesNotContain("studio");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    void anOwnToolWinsOverTheSharedOneOfThatName() {
        privates.put("", List.of("shared"));
        sync.syncOnSchedule();
        assertThat(registry.find("shared").orElseThrow().implementation()).contains("own");
        assertThat(registry.findFor("CUBE", "shared").orElseThrow().implementation()).contains("all");
    }
}
