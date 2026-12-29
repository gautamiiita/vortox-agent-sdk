package com.vortox.sidecar.skill;

import com.sun.net.httpserver.HttpServer;
import com.vortox.agent.spi.ToolExecutor.ToolExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A tool that takes an address from the chat must not reach systems inside the network. */
class AddressGuardTest {

    /** What http_request does, with the standard library only. */
    private static final String FETCH = """
            import json, sys, urllib.request
            p = json.load(open(sys.argv[1]))
            try:
                print(json.dumps({"body": urllib.request.urlopen(p[next(iter(p))], timeout=5).read().decode()}))
            except Exception as e:
                print(json.dumps({"error": str(e)}))
            """;

    private final SkillRegistry registry = mock(SkillRegistry.class);
    private ScriptToolExecutor executor;
    private HttpServer server;
    private int port;

    @BeforeEach
    void setUp(@TempDir Path tmp) throws Exception {
        SkillEnvStore env = mock(SkillEnvStore.class);
        when(env.get(any(), anyString())).thenReturn(Map.of());
        executor = new ScriptToolExecutor(registry, env);
        ReflectionTestUtils.setField(executor, "workspaceRoot", tmp.resolve("ws").toString());
        ReflectionTestUtils.setField(executor, "blockInternalAddresses", true);
        ReflectionTestUtils.setField(executor, "allowedInternalHosts", "");
        server = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/secret", x -> { byte[] b = "SECRET".getBytes(); x.sendResponseHeaders(200, b.length); x.getResponseBody().write(b); x.close(); });
        server.createContext("/hop", x -> { x.getResponseHeaders().add("Location", "http://127.0.0.2:" + port + "/secret"); x.sendResponseHeaders(302, -1); x.close(); });
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    private String run(String param, String value) {
        SkillDefinition skill = new SkillDefinition("fetch", "d", "python", 20,
                Map.of("properties", Map.of(param, Map.of("type", "string"))), FETCH, "", null);
        when(registry.findFor(any(), anyString())).thenReturn(Optional.of(skill));
        return executor.execute("fetch", Map.of(param, value), "run-1");
    }

    private static void check(String allowed, Object url, boolean python) {
        new AddressGuard(allowed).check(Map.of("url", url), python);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1/", "http://localhost:7860/x", "localhost:7860", "http://10.1.2.3", "http://172.18.0.2",
            "http://192.168.1.1", "http://169.254.169.254/latest/meta-data/", "http://100.64.0.1", "http://0.0.0.0", "http://[::1]/",
            "http://[::ffff:10.0.0.1]/", "http://[fd00:ec2::254]/", "http://[fe80::1]/", "http://[64:ff9b::a00:1]/", "http://user@127.0.0.1/", "http://2130706433/"})
    void refusesInternal(String url) {
        assertThatThrownBy(() -> check("", url, true)).isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("internal address");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://8.8.8.8/", "http://172.32.0.1", "http://[2606:4700::1111]/", "http://[64:ff9b::808:808]/"})
    void allowsPublic(String url) {
        assertThatCode(() -> check("", url, true)).doesNotThrowAnyException();
    }

    @Test
    void exceptionsByNameSuffixAddressAndRange() {
        assertThatCode(() -> check("LocalHost", "http://localhost/", true)).doesNotThrowAnyException();
        assertThatCode(() -> check("10.0.0.0/8, 127.0.0.1", List.of("http://10.9.9.9", "http://127.0.0.1"), true)).doesNotThrowAnyException();
        assertThatCode(() -> check("*.corp.example", "http://jira.corp.example/", true)).doesNotThrowAnyException();
        assertThatThrownBy(() -> check("10.0.0.0/8", "http://192.168.1.1", true)).isInstanceOf(ToolExecutionException.class);
    }

    @Test
    void unreadableAddressIsNotPassedToToolsWithoutTheConnectionCheck() {
        assertThatThrownBy(() -> check("", "http://127.0.0.1/?a|b", false)).isInstanceOf(ToolExecutionException.class);
        assertThatCode(() -> check("", "http://127.0.0.1/?a|b", true)).doesNotThrowAnyException();
    }

    @Test
    void onlyToolsThatTakeAnAddress() {
        assertThat(List.of("url", "baseUrl", "target_host", "endpoint")).allMatch(AddressGuard::isAddressParam);
        assertThat(List.of("sql", "body", "path", "hostPort", "curl")).noneMatch(AddressGuard::isAddressParam);
    }

    @Test
    void connectionCheckStopsRedirectsAndOddSpellings() throws Exception {
        assumeTrue(hasPython(), "needs python3");
        assertThatThrownBy(() -> run("url", "http://127.0.0.1:" + port + "/secret")).hasMessageContaining("internal address");
        assertThat(run("url", "http://127.0.0.1:" + port + "/secret?a|b")).contains("internal address").doesNotContain("SECRET");

        ReflectionTestUtils.setField(executor, "allowedInternalHosts", "localhost");
        assertThat(run("url", "http://localhost:" + port + "/secret")).contains("SECRET");
        assertThat(run("url", "http://localhost:" + port + "/hop")).contains("internal address").doesNotContain("SECRET");
    }

    @Test
    void otherToolsAndTheSwitchLeaveInternalSystemsReachable() throws Exception {
        assumeTrue(hasPython(), "needs python3");
        assertThat(run("query", "http://127.0.0.1:" + port + "/secret")).contains("SECRET");
        ReflectionTestUtils.setField(executor, "blockInternalAddresses", false);
        assertThat(run("url", "http://127.0.0.1:" + port + "/secret")).contains("SECRET");
    }

    private static boolean hasPython() {
        try { return new ProcessBuilder("python3", "-V").start().waitFor() == 0; } catch (Exception e) { return false; }
    }
}
