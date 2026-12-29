package com.vortox.sidecar.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/** An outage keeps the last known agent; a refusal by Vortox drops it (found 2026-12-29). */
class AnthropicKeyRefreshOutageTest {

    private FakeVortox vortox;
    private AnthropicKeyRefreshService keys;

    @BeforeEach
    void setUp() throws Exception {
        vortox = new FakeVortox();
        vortox.body = "{\"agentConfig\":{\"agentId\":\"dave\",\"model\":\"m\"}}";
        keys = new AnthropicKeyRefreshService(vortox.gateway());
        ReflectionTestUtils.setField(keys, "sdkApiKey", "vsk_x");
        ReflectionTestUtils.setField(keys, "tenantCodesRaw", "CUBE");
        keys.fetchOnSchedule();
        assertThat(keys.getAgentConfig("CUBE")).containsEntry("agentId", "dave");
    }

    @AfterEach void tearDown() { vortox.close(); }

    @ParameterizedTest
    @ValueSource(ints = {0, 500, 502, 503, 504})
    void anOutageKeepsTheAgent(int status) {
        vortox.status = status;
        keys.fetchOnSchedule();
        assertThat(keys.getAgentConfig("CUBE")).containsEntry("agentId", "dave");
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 429})
    void aRefusalDropsIt(int status) {
        vortox.status = status;
        keys.fetchOnSchedule();
        assertThat(keys.getAgentConfig("CUBE")).isNull();
    }
}
