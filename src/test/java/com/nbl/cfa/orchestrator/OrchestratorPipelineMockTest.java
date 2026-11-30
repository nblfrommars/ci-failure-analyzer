package com.nbl.cfa.orchestrator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.ArgumentCaptor;
import org.mockito.MockitoAnnotations;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class OrchestratorPipelineMockTest {

    @Mock
    private OpenClawAgentClient agentClient;

    @Mock
    private OrchestratorAuditStore auditStore;

    private OrchestratorPipeline pipeline;
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        OrchestratorCoordinator coordinator = new OrchestratorCoordinator(agentClient,
                new OrchestratorStateMachine(), auditStore, jsonMapper);
        pipeline = new OrchestratorPipeline(coordinator);
    }

    @Test
    void mockPassBranchEndsAtPromotionPending() {
        String sha = "a".repeat(40);
        String image = "ghcr.io/nblfrommars/ci-sandbox:sha-" + sha;
        when(agentClient.call(eq("deploy"), any())).thenReturn(result("ok", """
                {"output":{"image":"%s","health":"healthy"}}
                """.formatted(image)));
        when(agentClient.call(eq("test"), any())).thenReturn(testReply("run-test", true));

        AgentTask test = new AgentTask("run-test", "test", Map.of("head_sha", sha,
                "changed_files", java.util.List.of("app/src/App.tsx"), "diff_summary", "Modified the app"));
        OrchestratorContext result = pipeline.run(initial(), new AgentTask("run-deploy", "deploy", Map.of("tag", image)), test,
                task("triage"), new AgentTask("run-rollback", "deploy", Map.of("action", "rollback")),
                new AgentTask("run-heal", "test", Map.of("action", "heal")));

        assertEquals(OrchestratorState.PROMOTE_PENDING, result.run().state());
        verify(auditStore).recordTransition(eq(7L), eq(OrchestratorState.TESTING), eq(OrchestratorEvent.TEST_PASSED),
                eq(OrchestratorState.PROMOTE_PENDING), eq("test"), eq("ok"), any());
        verify(agentClient).call("test", test);
        verify(agentClient, never()).call(eq("triage"), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyBindsApprovalToTheMatchingHealthyDeployment(boolean matchingImage) {
        String image = "ghcr.io/nblfrommars/ci-sandbox:sha-" + "a".repeat(40);
        String reported = matchingImage ? image : image.replace("a".repeat(40), "b".repeat(40));
        when(agentClient.call(eq("deploy"), any())).thenReturn(result("ok", """
                {"output":{"image":"%s","health":"healthy"}}
                """.formatted(reported)));
        JsonNode testPayload = testReply("run-test", true).payload();
        ((tools.jackson.databind.node.ObjectNode) testPayload).put("tested_image", "agent supplied image");
        when(agentClient.call(eq("test"), any())).thenReturn(new AgentInvocationResult("test", false, 0, testPayload, ""));

        pipeline.run(initial(), new AgentTask("run-deploy", "deploy", Map.of("tag", image)), task("test"),
                task("triage"), task("deploy"), task("test"));

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(auditStore).recordTransition(eq(7L), eq(OrchestratorState.TESTING), eq(OrchestratorEvent.TEST_PASSED),
                eq(OrchestratorState.PROMOTE_PENDING), eq("test"), eq("ok"), json.capture());
        JsonNode tested = jsonMapper.readTree(json.getValue());
        if (matchingImage) {
            assertEquals(image, tested.path("tested_image").asText());
        } else {
            assertFalse(tested.has("tested_image"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong-image", "unhealthy", "missing-image"})
    void doesNotCallContextualTestWhenStagingCannotBeVerified(String deployment) {
        String sha = "a".repeat(40);
        String image = "ghcr.io/nblfrommars/ci-sandbox:sha-" + sha;
        String reported = switch (deployment) {
            case "wrong-image" -> image.replace(sha, "b".repeat(40));
            case "missing-image" -> "";
            default -> image;
        };
        when(agentClient.call(eq("deploy"), any())).thenReturn(result("ok", """
                {"output":{"image":"%s","health":"%s"}}
                """.formatted(reported, "unhealthy".equals(deployment) ? "unhealthy" : "healthy")));
        AgentTask testTask = new AgentTask("run-test", "test", Map.of("head_sha", sha));
        OrchestratorContext result = pipeline.run(initial(),
                new AgentTask("run-deploy", "deploy", Map.of("tag", image)), testTask,
                task("triage"), task("deploy"), task("test"));

        assertEquals(OrchestratorState.NEEDS_HUMAN, result.run().state());
        verify(agentClient, never()).call(eq("test"), any());
        verify(auditStore).recordTransition(7L, OrchestratorState.TESTING, OrchestratorEvent.TEST_NEEDS_HUMAN,
                OrchestratorState.NEEDS_HUMAN, "test", "staging_sha_unverified", "{}");
    }

    @Test
    void mockAppBugBranchRollsBackAndStopsForHuman() {
        when(agentClient.call(eq("deploy"), any())).thenReturn(result("ok", "{}"));
        when(agentClient.call(eq("test"), any())).thenReturn(testReply("run-test", false));
        when(agentClient.call(eq("triage"), any())).thenReturn(reply("""
                {"task_id":"run-triage","status":"ok","summary":"HTTP 500",
                 "output":{"verdict":"APP_BUG","reason":"App request failed","evidence":["HTTP 500"]}}
                """));
        when(agentClient.call(eq("deploy"), any())).thenReturn(
                result("ok", "{}"), result("ok", "{}"));

        OrchestratorContext result = pipeline.run(initial(), task("deploy"), task("test"),
                task("triage"), new AgentTask("run-rollback", "deploy", Map.of("action", "rollback")),
                new AgentTask("run-heal", "test", Map.of("action", "heal")));

        assertEquals(OrchestratorState.NEEDS_HUMAN, result.run().state());
        verify(agentClient).call("triage", new AgentTask("run-triage", "triage", Map.of(
                "mock", true, "test_path", "counter.spec.ts", "failures",
                jsonMapper.readTree("[{\"title\":\"counter\",\"error\":\"HTTP 500\"}]"))));
    }

    @Test
    void mockStaleTestBranchHealsAndReturnsToTesting() {
        when(agentClient.call(eq("deploy"), any())).thenReturn(result("ok", "{}"));
        when(agentClient.call(eq("test"), any())).thenReturn(
                testReply("run-test", false), result("ok", "{}"));
        when(agentClient.call(eq("triage"), any())).thenReturn(reply("""
                {"verdict":"STALE_TEST","reason":"Locator changed","evidence":["text changed"]}
                """));

        OrchestratorContext result = pipeline.run(initial(), task("deploy"), task("test"),
                task("triage"), new AgentTask("run-rollback", "deploy", Map.of("action", "rollback")),
                new AgentTask("heal", "test", Map.of("action", "heal", "heal_round", 1)));

        assertEquals(OrchestratorState.TESTING, result.run().state());
    }

    @Test
    void testContractErrorStopsWithoutTriage() {
        when(agentClient.call(eq("deploy"), any())).thenReturn(result("ok", "{}"));
        when(agentClient.call(eq("test"), any())).thenReturn(testReply("wrong-task", true));

        assertEquals(OrchestratorState.NEEDS_HUMAN, run().run().state());
        verify(auditStore).recordTransition(7L, OrchestratorState.TESTING, OrchestratorEvent.TEST_NEEDS_HUMAN,
                OrchestratorState.NEEDS_HUMAN, "test", "invalid_reply", "{}");
        verify(agentClient, never()).call(eq("triage"), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"cli_error", "cli_exit_1", "timeout", "invalid_reply"})
    void triageFailuresArePersisted(String failure) {
        when(agentClient.call(eq("deploy"), any())).thenReturn(result("ok", "{}"));
        when(agentClient.call(eq("test"), any())).thenReturn(testReply("run-test", false));
        when(agentClient.call(eq("triage"), any())).thenAnswer(call -> switch (failure) {
            case "cli_error" -> throw new IllegalStateException("Cannot start CLI");
            case "cli_exit_1" -> new AgentInvocationResult("triage", false, 1, null, "Provider failed");
            case "timeout" -> new AgentInvocationResult("triage", true, -1, null, "");
            default -> reply("{\"verdict\":\"unknown\"}");
        });

        assertEquals(OrchestratorState.NEEDS_HUMAN, run().run().state());
        verify(auditStore).recordTransition(7L, OrchestratorState.TRIAGING, OrchestratorEvent.TRIAGE_NEEDS_HUMAN,
                OrchestratorState.NEEDS_HUMAN, "triage", failure, "{}");
    }

    private OrchestratorContext run() {
        return pipeline.run(initial(), task("deploy"), task("test"), task("triage"),
                new AgentTask("run-rollback", "deploy", Map.of("action", "rollback")),
                new AgentTask("run-heal", "test", Map.of("action", "heal")));
    }

    private AgentInvocationResult testReply(String taskId, boolean passed) {
        String failures = passed ? "[]" : "[{\"title\":\"counter\",\"error\":\"HTTP 500\"}]";
        JsonNode payload = jsonMapper.readTree("""
                {"task_id":"%s","status":"%s","summary":"Playwright result",
                 "output":{"passed":%s,"failures":%s,"test_path":"counter.spec.ts"}}
                """.formatted(taskId, passed ? "ok" : "failed", passed, failures));
        return new AgentInvocationResult("test", false, 0, payload, "");
    }

    private AgentInvocationResult reply(String payload) {
        return new AgentInvocationResult("triage", false, 0, jsonMapper.readTree(payload), "");
    }

    private OrchestratorContext initial() {
        return new OrchestratorContext(7L, new OrchestratorRun("run-mock", OrchestratorState.RECEIVED));
    }

    private AgentTask task(String kind) {
        return new AgentTask("run-" + kind, kind, Map.of("mock", true));
    }

    private AgentInvocationResult result(String status, String payload) {
        String json = payload.equals("{}")
                ? "{\"status\":\"" + status + "\"}"
                : "{\"status\":\"" + status + "\"," + payload.substring(1);
        return new AgentInvocationResult("mock", false, 0,
                jsonMapper.readTree(json), "{}" );
    }
}
