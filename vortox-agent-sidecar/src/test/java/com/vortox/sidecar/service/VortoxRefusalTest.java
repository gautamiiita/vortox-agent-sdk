package com.vortox.sidecar.service;

import com.vortox.sidecar.api.AgentRunRequest;
import com.vortox.sidecar.api.AgentRunResponse;
import com.vortox.sidecar.skill.ScriptToolExecutor;
import com.vortox.sidecar.skill.SkillRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * A tenant's own key (no tenant code) follows a refusal by Vortox. It used to keep its agent: a daily
 * limit set in Vortox did not stop a single run (found 2026-12-29).
 */
class VortoxRefusalTest {

    private static final String AGENT = "{\"agentConfig\":{\"agentId\":\"dave\",\"model\":\"m\"}}";
    private static final String DAILY = "{\"error\":\"Daily request limit exceeded (1/day)\"}";
    private FakeVortox vortox;
    private AnthropicKeyRefreshService keys;

    @BeforeEach
    void setUp() throws Exception {
        vortox = new FakeVortox();
        keys = new AnthropicKeyRefreshService(vortox.gateway());
        ReflectionTestUtils.setField(keys, "sdkApiKey", "vsk_x");
        answer(200, AGENT);
        assertThat(keys.getAgentConfig()).containsEntry("agentId", "dave");
    }

    @AfterEach void tearDown() { vortox.close(); }

    private void answer(int status, String body) {
        vortox.status = status;
        vortox.body = body;
        keys.fetchOnSchedule();
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 429})
    void aRefusalDropsTheAgentAndSaysWhy(int status) {
        answer(status, DAILY);
        assertThat(keys.getAgentConfig()).isNull();
        assertThat(keys.refusal(null)).isEqualTo("Daily request limit exceeded (1/day)");
    }

    @Test
    void itIsBackAtTheNextUseOnceTheLimitIsRaised() {
        answer(429, DAILY);
        vortox.status = 200;
        vortox.body = AGENT;
        assertThat(keys.getAgentConfig()).containsEntry("agentId", "dave");
        assertThat(keys.refusal(null)).isNull();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 404, 502})
    void anOutageIsNoRefusal(int status) {
        answer(status, "no json");
        assertThat(keys.getAgentConfig()).containsEntry("agentId", "dave");
        assertThat(keys.refusal(null)).isNull();
    }

    @Test
    void theLimitPerMinuteIsAPauseNotARefusal() {
        answer(429, "{\"error\":\"Rate limit exceeded (10 req/min)\"}");
        assertThat(keys.getAgentConfig()).containsEntry("agentId", "dave");
        assertThat(keys.refusal(null)).isNull();
    }

    @Test
    void aRefusedRunDoesNotStartEvenWithAKeyOfItsOwn() {
        answer(429, DAILY);
        AgentService service = new AgentService(new SkillRegistry(), mock(ScriptToolExecutor.class));
        ReflectionTestUtils.setField(service, "anthropicKeyRefreshService", keys);

        AgentRunResponse r = service.run(new AgentRunRequest("hi", null, null, "m", 1, "sk-own", null, null, null, null, null));

        assertThat(r.status()).isEqualTo("FAILED");
        assertThat(r.toString()).contains("Daily request limit exceeded (1/day)");
    }
}
