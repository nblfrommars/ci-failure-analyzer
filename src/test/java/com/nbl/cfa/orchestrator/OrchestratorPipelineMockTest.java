package com.nbl.cfa.orchestrator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.List;
import java.nio.file.Path;
import com.nbl.cfa.github.GitHubApiClient;
import com.nbl.cfa.repo.RepoRegistry;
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

    private static final String STAGING = "http://127.0.0.1:5173";
    private static final String SHA = "a".repeat(40);
    private static final String IMAGE = "ghcr.io/nblfrommars/ci-sandbox:sha-" + SHA;
    private static final String BASELINE = "ghcr.io/nblfrommars/ci-sandbox:sha-" + "b".repeat(40);
    private static final String ORIGINAL = "await expect(page.getByText('old label')).toBeVisible();";
    private static final String REPAIRED = "await expect(page.getByText('new label')).toBeVisible();";
    @Mock
    private OpenClawAgentClient agentClient;

    @Mock
    private OrchestratorAuditStore auditStore;

    @Mock private StaleTestSupport staleTests;

    private OrchestratorPipeline pipeline;
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        OrchestratorCoordinator coordinator = new OrchestratorCoordinator(agentClient,
                new OrchestratorStateMachine(), auditStore, jsonMapper);
        pipeline = new OrchestratorPipeline(coordinator, staleTests,
                new FixEligibility(new RepoRegistry(Path.of("config/repos.yml"))));
    }

    @Test
    void mockPassBranchEndsAtPromotionPending() {
        String sha = "a".repeat(40);
        String image = "ghcr.io/nblfrommars/ci-sandbox:sha-" + sha;
        when(agentClient.call(eq("deploy"), any())).thenReturn(result("ok", """
                {"output":{"image":"%s","health":"healthy","url":"%s"}}
                """.formatted(image, STAGING)));
        when(agentClient.call(eq("test"), any())).thenReturn(testReply("run-test", true));

        AgentTask test = new AgentTask("run-test", "test", Map.of("head_sha", sha,
                "changed_files", java.util.List.of("app/src/App.tsx"), "diff_summary", "Modified the app"));
        OrchestratorContext result = pipeline.run(initial(), new AgentTask("run-deploy", "deploy",
                        Map.of("tag", image, "staging_url", STAGING)), test,
                task("triage"), new AgentTask("run-rollback", "deploy", Map.of("action", "rollback")),
                new AgentTask("run-heal", "test", Map.of("action", "heal")));

        assertEquals(OrchestratorState.PROMOTE_PENDING, result.run().state());
        verify(auditStore).recordTransition(eq(7L), eq(OrchestratorState.TESTING), eq(OrchestratorEvent.TEST_PASSED),
                eq(OrchestratorState.PROMOTE_PENDING), eq("test"), eq("ok"), any());
        var input = new java.util.HashMap<>(test.input());
        input.put("staging_url", STAGING);
        input.put("staging_health", "healthy");
        verify(agentClient).call("test", new AgentTask(test.taskId(), test.task(), input));
        verify(agentClient, never()).call(eq("triage"), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "e2e/tests/ai-generated", "app/src/counter.spec.ts", "tests/../counter.spec.ts"})
    void doesNotAcceptPassingResultWithoutAnAllowedSpecPath(String path) {
        when(agentClient.call(eq("deploy"), any())).thenReturn(result("ok", "{}"));
        var testResult = testReply("run-test", true);
        ((tools.jackson.databind.node.ObjectNode) testResult.payload().path("output")).put("test_path", path);
        when(agentClient.call(eq("test"), any())).thenReturn(testResult);

        var result = pipeline.run(initial(), task("deploy"), task("test"),
                task("triage"), task("deploy"), task("test"));

        assertEquals(OrchestratorState.NEEDS_HUMAN, result.run().state());
        verify(auditStore).recordTransition(eq(7L), eq(OrchestratorState.TESTING),
                eq(OrchestratorEvent.TEST_NEEDS_HUMAN), eq(OrchestratorState.NEEDS_HUMAN),
                eq("test"), eq("test_spec_path_invalid"), any());
        verify(auditStore, never()).recordTransition(anyLong(), any(), eq(OrchestratorEvent.TEST_PASSED),
                any(), any(), any(), any());
    }

    @Test
    void rejectsDeploymentUrlOutsideTheRegistry() {
        String image = "ghcr.io/nblfrommars/ci-sandbox:sha-" + "a".repeat(40);
        when(agentClient.call(eq("deploy"), any())).thenReturn(result("ok", """
                {"output":{"image":"%s","health":"healthy","url":"http://127.0.0.1:5123"}}
                """.formatted(image)));

        assertEquals(OrchestratorState.NEEDS_HUMAN,
                pipeline.run(initial(), new AgentTask("run-deploy", "deploy", Map.of("tag", image, "staging_url", STAGING)),
                        task("test"), task("triage"), task("deploy"), task("test")).run().state());
        verify(agentClient, never()).call(eq("test"), any());
        verify(auditStore).recordTransition(7L, OrchestratorState.TESTING, OrchestratorEvent.TEST_NEEDS_HUMAN,
                OrchestratorState.NEEDS_HUMAN, "test", "staging_url_unverified", "{}");
    }

    @Test
    void forwardsSanitizedFailureEvidenceWithPipelineSha() {
        String sha = "a".repeat(40);
        String image = "ghcr.io/nblfrommars/ci-sandbox:sha-" + sha;
        when(agentClient.call(eq("deploy"), any())).thenReturn(result("ok", """
                {"output":{"image":"%s","health":"healthy","url":"%s"}}
                """.formatted(image, STAGING)));
        var payload = (tools.jackson.databind.node.ObjectNode) testReply("run-test", false).payload();
        var output = (tools.jackson.databind.node.ObjectNode) payload.path("output");
        output.put("output_tail", "Authorization: demo-sensitive-value\nexpected 1 received 0");
        output.put("artifact_ref", "ci-failure-testgen-a1b2c3d4");
        when(agentClient.call(eq("test"), any())).thenReturn(new AgentInvocationResult("test", false, 0, payload, ""));
        when(agentClient.call(eq("triage"), any())).thenReturn(reply("""
                {"verdict":"needs_human","reason":"Need more evidence","evidence":[]}
                """));

        var test = new AgentTask("run-test", "test", Map.of("head_sha", sha));
        pipeline.run(initial(), new AgentTask("run-deploy", "deploy", Map.of("tag", image, "staging_url", STAGING)),
                test, task("triage"), task("deploy"), task("test"));

        var request = ArgumentCaptor.forClass(AgentTask.class);
        verify(agentClient).call(eq("triage"), request.capture());
        var input = request.getValue().input();
        assertEquals(sha, input.get("head_sha"));
        assertEquals("tests/counter.spec.ts", input.get("test_path"));
        assertEquals("[redacted]\nexpected 1 received 0", input.get("output_tail"));
        assertEquals("ci-failure-testgen-a1b2c3d4", input.get("artifact_ref"));
        assertEquals("counter", ((JsonNode) input.get("failures")).get(0).path("title").asText());
        var auditPayload = ArgumentCaptor.forClass(String.class);
        verify(auditStore).recordTransition(eq(7L), eq(OrchestratorState.TESTING), eq(OrchestratorEvent.TEST_FAILED),
                eq(OrchestratorState.TRIAGING), eq("test"), eq("failed"), auditPayload.capture());
        assertFalse(auditPayload.getValue().contains("demo-sensitive-value"));
        assertEquals(input.get("output_tail"), jsonMapper.readTree(auditPayload.getValue())
                .path("output").path("output_tail").asText());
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
                "mock", true, "test_path", "tests/counter.spec.ts", "failures",
                jsonMapper.readTree("[{\"title\":\"counter\",\"error\":\"HTTP 500\"}]"))));
    }

    @Test
    void healedTestOpensReviewAfterTrustedValidation() throws Exception {
        StaleTestSupport.Spec spec = mockHeal("passed");
        when(staleTests.publish(spec, REPAIRED, SHA)).thenReturn(new GitHubApiClient.TestPullRequest(
                "https://github.com/nblfrommars/ci-sandbox/pull/20", "ai/tests-heal-123"));
        assertEquals(OrchestratorState.TEST_PR_PENDING, runHeal().run().state());
        var calls = org.mockito.Mockito.inOrder(staleTests);
        calls.verify(staleTests).validate(spec, REPAIRED, IMAGE, STAGING);
        calls.verify(staleTests).publish(spec, REPAIRED, SHA);
        verify(auditStore, never()).recordTransition(anyLong(), any(), eq(OrchestratorEvent.TEST_PASSED),
                any(), any(), any(), any());
    }

    @Test
    void noFourthHealWhenTestsKeepFailing() throws Exception {
        StaleTestSupport.Spec spec = mockHeal("failed");
        assertEquals(OrchestratorState.NEEDS_HUMAN, runHeal().run().state());
        verify(staleTests, times(3)).validate(eq(spec), any(), eq(IMAGE), eq(STAGING));
        verify(agentClient, times(4)).call(eq("triage"), any());
        verify(staleTests, never()).publish(any(), any(), any());
        var audit = ArgumentCaptor.forClass(String.class);
        verify(auditStore).recordTransition(eq(7L), eq(OrchestratorState.TRIAGING),
                eq(OrchestratorEvent.HEAL_LIMIT_REACHED), eq(OrchestratorState.NEEDS_HUMAN), eq("triage"),
                eq("heal_limit_reached"), audit.capture());
        assertEquals(3, jsonMapper.readTree(audit.getValue()).path("heal_round").asInt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"APP_BUG", "needs_human"})
    void obeysTriageVerdictAfterFailedHeal(String verdict) throws Exception {
        StaleTestSupport.Spec spec = mockHeal("failed");
        when(agentClient.call(eq("triage"), any())).thenReturn(triageReply("STALE_TEST"), triageReply(verdict));
        assertEquals(OrchestratorState.NEEDS_HUMAN, runHeal().run().state());
        verify(staleTests).validate(spec, REPAIRED, IMAGE, STAGING);
        verify(staleTests, never()).publish(any(), any(), any());
        if ("APP_BUG".equals(verdict)) {
            verify(agentClient).call("deploy", new AgentTask("run-rollback", "deploy", Map.of("action", "rollback",
                    "expected_current_image", IMAGE, "expected_previous_image", BASELINE)));
        }
    }

    private StaleTestSupport.Spec mockHeal(String validation) throws Exception {
        var repo = new RepoRegistry(Path.of("config/repos.yml")).find("nblfrommars/ci-sandbox").orElseThrow();
        var spec = new StaleTestSupport.Spec(repo, 99, 123, "tests/counter.spec.ts", Path.of("counter.spec.ts"), ORIGINAL);
        when(agentClient.call(eq("deploy"), any())).thenReturn(result("ok", """
                {"output":{"image":"%s","health":"healthy","url":"%s","previous_image":"%s"}}
                """.formatted(IMAGE, STAGING, BASELINE)), reply("""
                {"task_id":"run-rollback","status":"ok","output":{"rolled_back_to":"%s","health":"healthy"}}
                """.formatted(BASELINE)));
        when(agentClient.call(eq("test"), any())).thenAnswer(call -> {
            AgentTask test = call.getArgument(1);
            if ("run-test".equals(test.taskId())) {
                return testReply("run-test", false);
            }
            return reply("""
                    {"task_id":"%s","status":"ok","summary":"Correct locator",
                     "output":{"old_locator":"getByText('old label')","new_locator":"getByText('new label')"}}
                    """.formatted(test.taskId()));
        });
        when(agentClient.call(eq("triage"), any())).thenReturn(triageReply("STALE_TEST"));
        when(staleTests.load(any(), eq("tests/counter.spec.ts"))).thenReturn(spec);
        when(staleTests.selectors(any())).thenReturn(List.of("getByText('old label')"));
        when(staleTests.apply(any(), eq("getByText('old label')"), eq("getByText('new label')"))).thenReturn(REPAIRED);
        when(staleTests.validate(spec, REPAIRED, IMAGE, STAGING)).thenReturn(jsonMapper.readTree("""
                {"status":"%s","output":"1 failed","tested_image":"%s","staging_url":"%s"}
                """.formatted(validation, IMAGE, STAGING)));
        return spec;
    }

    private AgentInvocationResult triageReply(String verdict) {
        return reply("""
                {"verdict":"%s","reason":"Confirmed from test evidence","evidence":["text changed"]}
                """.formatted(verdict));
    }

    private OrchestratorContext runHeal() {
        return pipeline.run(initial(), new AgentTask("run-deploy", "deploy", Map.of("tag", IMAGE, "staging_url", STAGING)),
                new AgentTask("run-test", "test", Map.of("head_sha", SHA)), task("triage"),
                new AgentTask("run-rollback", "deploy", Map.of("action", "rollback")),
                new AgentTask("run-heal", "test", Map.of("action", "heal")));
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

    @Test
    void recordsAnEligibleFixCandidateFromTheTestFailureInAudit() {
        when(agentClient.call(eq("deploy"), any())).thenReturn(result("ok", "{}"));
        var failedTest = reply("""
                {"task_id":"run-test","status":"failed","summary":"Playwright failed",
                 "output":{"passed":false,"failures":[{"title":"app","error":"Error at app/src/App.tsx:4:1"}]}}
                """);
        when(agentClient.call(eq("test"), any())).thenReturn(failedTest);
        when(agentClient.call(eq("triage"), any())).thenReturn(triageReply("APP_BUG"));
        var result = pipeline.run(initial(), task("deploy"), task("test"),
                new AgentTask("run-triage", "triage", Map.of("repo_full_name", "nblfrommars/ci-sandbox")),
                new AgentTask("run-rollback", "deploy", Map.of("action", "rollback")), task("test"));
        assertEquals(OrchestratorState.NEEDS_HUMAN, result.run().state());
        var payload = ArgumentCaptor.forClass(String.class);
        verify(auditStore).recordTransition(eq(7L), eq(OrchestratorState.TRIAGING),
                eq(OrchestratorEvent.TRIAGE_APP_BUG), eq(OrchestratorState.ROLLING_BACK),
                eq("triage"), eq("ok"), payload.capture());
        var decision = jsonMapper.readTree(payload.getValue()).path("fix_eligibility");
        assertEquals("app/src/App.tsx", decision.path("file").asText());
        assertEquals("ai/fix-7", decision.path("branch").asText());
    }

    private AgentInvocationResult testReply(String taskId, boolean passed) {
        String failures = passed ? "[]" : "[{\"title\":\"counter\",\"error\":\"HTTP 500\"}]";
        JsonNode payload = jsonMapper.readTree("""
                {"task_id":"%s","status":"%s","summary":"Playwright result",
                 "output":{"passed":%s,"failures":%s,"test_path":"tests/counter.spec.ts","staging_url":"%s"}}
                """.formatted(taskId, passed ? "ok" : "failed", passed, failures, STAGING));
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
