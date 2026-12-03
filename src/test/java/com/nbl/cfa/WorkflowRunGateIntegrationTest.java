package com.nbl.cfa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.nbl.cfa.analyzer.FailureAnalysisStore;
import com.nbl.cfa.analyzer.FailureAnalysisCompletion;
import com.nbl.cfa.analyzer.FailureAnalyzer;
import com.nbl.cfa.analyzer.FailureStatistics;
import com.nbl.cfa.classifier.FailureClassifier;
import com.nbl.cfa.github.GitHubApiClient;
import com.nbl.cfa.messaging.RabbitConfig;
import com.nbl.cfa.orchestrator.OrchestratorAuditStore;
import com.nbl.cfa.orchestrator.AgentInvocationResult;
import com.nbl.cfa.orchestrator.FixEligibility;
import com.nbl.cfa.orchestrator.FixProposalStore;
import com.nbl.cfa.orchestrator.FixProposalWorker;
import com.nbl.cfa.orchestrator.OrchestratorEvent;
import com.nbl.cfa.orchestrator.OrchestratorState;
import com.nbl.cfa.orchestrator.AgentTask;
import com.nbl.cfa.orchestrator.OpenClawAgentClient;
import com.nbl.cfa.orchestrator.OrchestratorCoordinator;
import com.nbl.cfa.orchestrator.OrchestratorPipeline;
import com.nbl.cfa.orchestrator.OrchestratorStateMachine;
import com.nbl.cfa.orchestrator.WorkflowRunOrchestratorTrigger;
import com.nbl.cfa.persistence.PipelineStore;
import com.nbl.cfa.repo.RepoRegistry;
import com.nbl.cfa.webhook.WorkflowRunMessage;
import com.nbl.cfa.webhook.GitHubWebhookController;
import com.nbl.cfa.webhook.WebhookSignatureVerifier;
import com.nbl.cfa.worker.WorkflowRunWorker;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {"cfa.telegram.enabled=false", "cfa.analyzer.enabled=true",
        "cfa.orchestrator.enabled=false"})
@Import(TestcontainersConfiguration.class)
class WorkflowRunGateIntegrationTest {

    private static final String REPO = "nblfrommars/ci-sandbox";
    private static final String PLAYWRIGHT = ".github/workflows/playwright.yml";
    private static final String IMAGE = ".github/workflows/build-image.yml";
    private static final String BEFORE = "0f".repeat(20);
    private static final String SECRET = "test-signature-secret";
    private static final String GENERATED = "app/e2e/tests/ai-generated/";

    @Autowired private JdbcClient jdbc;
    @Autowired private PipelineStore store;
    @Autowired private OrchestratorAuditStore auditStore;
    @Autowired private FailureAnalysisStore analyses;
    @Autowired private FailureAnalysisCompletion completion;
    @Autowired private FixEligibility fix;
    @Autowired private FixProposalStore proposals;
    @Autowired private JsonMapper json;
    @MockitoBean private FailureAnalyzer scheduledAnalyzer;

    private WorkflowRunWorker worker;
    private OrchestratorPipeline pipeline;
    private GitHubApiClient github;
    private GitHubWebhookController webhook;
    private OpenClawAgentClient agents;

    @BeforeEach
    void wireWorker() {
        jdbc.sql("DELETE FROM failure_analysis").update();
        pipeline = mock(OrchestratorPipeline.class);
        github = mock(GitHubApiClient.class);
        agents = mock(OpenClawAgentClient.class);
        var coordinator = new OrchestratorCoordinator(agents, new OrchestratorStateMachine(), auditStore, json);
        var trigger = new WorkflowRunOrchestratorTrigger(coordinator, pipeline,
                new RepoRegistry(Path.of("config/repos.yml")), store, github, IMAGE, PLAYWRIGHT, "test-model");
        var factory = new StaticListableBeanFactory(Map.of("trigger", trigger));
        var classifier = mock(FailureClassifier.class);
        when(classifier.classify(any())).thenThrow(new IllegalStateException("fixture"));
        worker = new WorkflowRunWorker(json, store, github, classifier,
                factory.getBeanProvider(WorkflowRunOrchestratorTrigger.class), analyses);
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        doAnswer(call -> {
            worker.handle(call.getArgument(1));
            return null;
        }).when(rabbit).convertAndSend(eq(RabbitConfig.WORKFLOW_RUN_QUEUE), any(Object.class));
        webhook = new GitHubWebhookController(new WebhookSignatureVerifier(SECRET), json, rabbit);
    }

    @Test
    void imageFirstWaitsForPlaywrightAndNeverReplaysTheSameBuildAttempt() throws Exception {
        String sha = "a".repeat(40);
        sendPush("main", sha, BEFORE);
        send(200, 1, sha, IMAGE, "success");
        assertEquals(1, storedRuns(200));
        verifyNoInteractions(pipeline);

        send(201, 1, sha.toUpperCase(), PLAYWRIGHT, "success");
        send(200, 1, sha, IMAGE, "success");
        send(201, 1, sha, PLAYWRIGHT, "success");

        assertEquals(1, orchestrationRuns(200));
        verify(pipeline).run(any(), any(), any(), any(), any(), any());

        send(200, 2, sha, IMAGE, "success");
        assertEquals(2, orchestrationRuns(200));
        verify(pipeline, times(2)).run(any(), any(), any(), any(), any(), any());
    }

    @Test
    void requiresExactScopeAndTheLatestCompletedSuccessForEachWorkflow() throws Exception {
        String sha = "b".repeat(40);
        sendPush("main", sha, BEFORE);
        send(301, 1, sha, PLAYWRIGHT, "success");
        send(301, 2, sha, PLAYWRIGHT, "failure");
        send(301, 1, sha, PLAYWRIGHT, "success");
        send(302, 1, "c".repeat(40), PLAYWRIGHT, "success");
        send(303, 1, sha, REPO, "feature", "push", PLAYWRIGHT, "success");
        send(304, 1, sha, REPO, "main", "pull_request", PLAYWRIGHT, "success");
        send(305, 1, sha, "other/repo", "main", "push", PLAYWRIGHT, "success");
        send(306, 1, sha, IMAGE, "failure");
        send(306, 2, sha, IMAGE, "success");

        assertEquals(2, storedRuns(301));
        assertEquals(0, orchestrationRuns(306));
        verifyNoInteractions(pipeline);

        send(301, 3, sha, PLAYWRIGHT, "success");
        verify(pipeline).run(any(), any(), any(), any(), any(), any());
        assertEquals(1, orchestrationRuns(306));
    }

    @Test
    void concurrentRedeliveriesOfReadyBuildClaimOneAuditRun() throws Exception {
        String sha = "d".repeat(40);
        sendPush("main", sha, BEFORE);
        send(401, 1, sha, PLAYWRIGHT, "success");
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> {
                start.await();
                send(402, 1, sha, IMAGE, "success");
                return null;
            });
            var second = executor.submit(() -> {
                start.await();
                send(402, 1, sha, IMAGE, "success");
                return null;
            });
            start.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        }

        assertEquals(1, storedRuns(402));
        assertEquals(1, orchestrationRuns(402));
        verify(pipeline).run(any(), any(), any(), any(), any(), any());
    }

    @Test
    void lateSignedPushUnlocksTheDiffCheckAndSkipsGeneratedChanges() throws Exception {
        String sha = "e".repeat(40);
        send(501, 1, sha, PLAYWRIGHT, "success");
        send(502, 1, sha, IMAGE, "success");
        assertEquals(List.of("PUSH_RANGE_MISSING"), gateReasons(502));
        when(github.compareFiles(42L, REPO, BEFORE, sha)).thenReturn(List.of(
                new GitHubApiClient.ChangedFile(GENERATED + "renamed.spec.ts", GENERATED + "old.spec.ts", "renamed", 0, 0),
                new GitHubApiClient.ChangedFile(GENERATED + "second.spec.ts", "", "added", 1, 0)));

        sendPush("main", sha, BEFORE);
        send(502, 1, sha, IMAGE, "success");

        assertEquals(1, storedRuns(501));
        assertEquals(1, storedRuns(502));
        assertEquals(List.of("GENERATED_TESTS_ONLY", "PUSH_RANGE_MISSING"), gateReasons(502));
        verifyNoInteractions(pipeline);
    }

    @Test
    void mixedChangesAndRenamesAcrossTheGeneratedBoundaryStillDeploy() throws Exception {
        String into = "f".repeat(40);
        String out = "12".repeat(20);
        when(github.compareFiles(42L, REPO, BEFORE, into)).thenReturn(List.of(
                new GitHubApiClient.ChangedFile(GENERATED + "moved.ts", "app/src/moved.ts", "renamed", 0, 0)));
        when(github.compareFiles(42L, REPO, BEFORE, out)).thenReturn(List.of(
                new GitHubApiClient.ChangedFile(GENERATED + "other.ts", "", "added", 1, 0),
                new GitHubApiClient.ChangedFile("app/src/moved.ts", GENERATED + "moved.ts", "renamed", 0, 0)));
        sendPush("main", into, BEFORE);
        sendPush("main", out, BEFORE);
        send(601, 1, into, PLAYWRIGHT, "success");
        send(602, 1, into, IMAGE, "success");
        send(603, 1, out, PLAYWRIGHT, "success");
        send(604, 1, out, IMAGE, "success");

        verify(pipeline, times(2)).run(any(), any(), any(), any(), any(), any());
    }

    @Test
    void incompleteComparisonOrConflictingPushDoesNotDeploy() throws Exception {
        String incomplete = "13".repeat(20);
        String ambiguous = "14".repeat(20);
        sendPush("main", incomplete, BEFORE);
        when(github.compareFiles(42L, REPO, BEFORE, incomplete)).thenThrow(new IllegalStateException("incomplete"));
        send(701, 1, incomplete, PLAYWRIGHT, "success");
        send(702, 1, incomplete, IMAGE, "success");
        sendPush("main", ambiguous, BEFORE);
        sendPush("main", ambiguous, "15".repeat(20));
        send(703, 1, ambiguous, PLAYWRIGHT, "success");
        send(704, 1, ambiguous, IMAGE, "success");

        assertEquals(List.of("COMPARE_UNAVAILABLE_OR_INCOMPLETE"), gateReasons(702));
        assertEquals(List.of("PUSH_RANGE_UNVERIFIABLE"), gateReasons(704));
        verifyNoInteractions(pipeline);
    }

    @Test
    void storesAiTestBranchWorkflowsWithoutDeploying() throws Exception {
        String sha = "16".repeat(20);
        String branch = "ai/tests-counter";
        sendPush(branch, sha, BEFORE);
        send(801, 1, sha, REPO, branch, "push", PLAYWRIGHT, "success");
        send(802, 1, sha, REPO, branch, "push", IMAGE, "success");
        assertEquals(1, storedRuns(801));
        assertEquals(1, storedRuns(802));
        verifyNoInteractions(pipeline);
    }

    @Test
    void signedFailuresQueueOneAnalysisPerAttemptAndUseNumberedRedactedEvidence() throws Exception {
        String sha = "27".repeat(20);
        when(github.listJobs(42L, REPO, 901, 1)).thenReturn(List.of(new GitHubApiClient.Job(567, "npm", "failure")));
        when(github.downloadJobLog(42L, REPO, 567)).thenReturn(
                "Authorization: Bearer fixture-secret-value\nnpm error E404\n");
        sendSignedRun(901, 1, sha, PLAYWRIGHT, "failure");
        sendSignedRun(901, 1, sha, PLAYWRIGHT, "failure");
        sendSignedRun(901, 2, sha, PLAYWRIGHT, "failure");

        when(agents.call(eq("analyzer"), any())).thenAnswer(call -> {
            AgentTask task = call.getArgument(1);
            assertEquals(Map.of("repo_full_name", REPO, "run_id", 901L, "run_attempt", 1,
                     "head_sha", sha, "stage", "ci", "analysis_id", task.input().get("analysis_id")), task.input());
            var reply = json.createObjectNode().put("task_id", task.taskId())
                    .put("status", "ok").put("summary", "npm failed");
            reply.putObject("output").put("stage", "ci").put("error_type", "dependency")
                    .put("cause_code", "package_resolution").put("reason", "npm returned 404")
                    .putArray("evidence_lines").add(1);
            return new AgentInvocationResult("analyzer", false, 0, reply, "");
        });
        var analyzer = new FailureAnalyzer(analyses, agents, completion);
        analyzer.processNext();
        analyzer.processNext();
        assertEquals(List.of("ok", "needs_human"), analysisStatuses(901));
        assertEquals("package_resolution", analysisValue(901, "cause_code"));
        assertEquals("[1]", analysisValue(901, "cast(evidence_lines as text)"));
        assertEquals("[\"npm error E404\"]", analysisValue(901, "cast(evidence as text)"));
        verify(agents).call(eq("analyzer"), any());
    }

    @Test
    void signedBuildFailurePersistsRedactedDeployEvidenceAndValidatesReferences() throws Exception {
        String sha = "28".repeat(20);
        var coordinator = new OrchestratorCoordinator(agents, new OrchestratorStateMachine(), auditStore, json);
        var actualPipeline = new OrchestratorPipeline(coordinator, null, fix);
        when(pipeline.run(any(), any(), any(), any(), any(), any())).thenAnswer(call -> actualPipeline.run(
                call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3),
                call.getArgument(4), call.getArgument(5)));
        var deployReply = json.createObjectNode().put("task_id", "run-903-1")
                .put("status", "failed").put("summary", "pull failed");
        deployReply.putObject("output")
                .put("log", "Authorization: Bearer fixture-secret-value\nunauthorized: authentication required")
                .put("error", "Docker Compose pull failed");
        when(agents.call(eq("deploy"), any())).thenAnswer(call -> {
            AgentTask task = call.getArgument(1);
            return new AgentInvocationResult("deploy", false, 0,
                    deployReply.deepCopy().put("task_id", task.taskId()), "");
        });
        sendPush("main", sha, BEFORE);
        sendSignedRun(902, 1, sha, PLAYWRIGHT, "success");
        sendSignedRun(903, 1, sha, IMAGE, "success");
        sendSignedRun(903, 1, sha, IMAGE, "success");
        assertEquals(List.of("pending"), analysisStatuses(903));
        assertEquals(List.of(), alertEvents(903));
        assertTrue(analysisValue(903, "cast(evidence as text)").contains("authentication required"));
        assertFalse(analysisValue(903, "cast(evidence as text)").contains("fixture-secret-value"));
        assertFalse(jdbc.sql("SELECT CAST(payload AS text) FROM orchestrator_event WHERE id = "
                + "(SELECT deploy_event_id FROM failure_analysis a JOIN pipeline_run r ON r.id = a.pipeline_run_id "
                + "WHERE r.github_run_id = 903)").query(String.class).single().contains("fixture-secret-value"));
        when(agents.call(eq("analyzer"), any())).thenAnswer(call -> {
            AgentTask task = call.getArgument(1);
            assertEquals("deploy", task.input().get("stage"));
            assertEquals(903L, task.input().get("run_id"));
            assertTrue(task.input().containsKey("audit_id"));
            var reply = json.createObjectNode().put("task_id", task.taskId())
                    .put("status", "ok").put("summary", "Registry rejected the pull");
            reply.putObject("output").put("stage", "deploy").put("error_type", "deploy")
                    .put("cause_code", "registry_auth").put("reason", "Registry auth error")
                    .putArray("evidence_lines").add(Integer.valueOf(1).equals(task.input().get("run_attempt")) ? 80 : 1);
            return new AgentInvocationResult("analyzer", false, 0, reply, "");
        });
        var analyzer = new FailureAnalyzer(analyses, agents, completion);
        analyzer.processNext();
        assertEquals(List.of("failed"), analysisStatuses(903));
        sendSignedRun(903, 2, sha, IMAGE, "success");
        analyzer.processNext();
        assertEquals(List.of("failed", "ok"), analysisStatuses(903));
        assertEquals("registry_auth", jdbc.sql("""
                SELECT a.cause_code FROM failure_analysis a JOIN pipeline_run r ON r.id = a.pipeline_run_id
                 WHERE r.github_run_id = 903 AND r.run_attempt = 2
                """).query(String.class).single());
        assertEquals(List.of("NEEDS_HUMAN", "NEEDS_HUMAN"), jdbc.sql("""
                SELECT state FROM orchestrator_run WHERE github_run_id = 903 ORDER BY run_attempt
                """).query(String.class).list());
        assertEquals(List.of("missing_source_evidence", "deploy_cause_outside_repo_scope"), jdbc.sql("""
                SELECT e.status FROM orchestrator_event e JOIN orchestrator_run r ON r.id = e.orchestrator_run_id
                 WHERE r.github_run_id = 903 AND e.event = 'DEPLOY_NEEDS_HUMAN' ORDER BY r.run_attempt
                """).query(String.class).list());
        assertEquals(List.of("DEPLOY_NEEDS_HUMAN", "DEPLOY_NEEDS_HUMAN"), alertEvents(903));
        verify(agents, times(2)).call(eq("deploy"), any());
        verify(agents, times(2)).call(eq("analyzer"), any());
    }

    private List<String> analysisStatuses(long run) {
        return jdbc.sql("""
                SELECT a.status FROM failure_analysis a JOIN pipeline_run r ON r.id = a.pipeline_run_id
                 WHERE r.github_run_id = :run ORDER BY r.run_attempt
                """).param("run", run).query(String.class).list();
    }

    private List<String> alertEvents(long run) {
        return jdbc.sql("""
                SELECT e.event FROM telegram_alert t JOIN orchestrator_event e ON t.event_id = e.id
                JOIN orchestrator_run r ON r.id = e.orchestrator_run_id WHERE r.github_run_id = :run
                ORDER BY e.id
                """).param("run", run).query(String.class).list();
    }

    private String analysisValue(long run, String field) {
        return jdbc.sql("SELECT " + field + " FROM failure_analysis a JOIN pipeline_run r "
                + "ON r.id = a.pipeline_run_id WHERE r.github_run_id = :run AND r.run_attempt = 1")
                .param("run", run).query(String.class).single();
    }

    @Test
    void preparesOneFixAfterRollbackAndReusesItsCommitWhenDraftPublicationRetries() {
        String sha = "33".repeat(20);
        String candidate = "44".repeat(20);
        long run = 1007;
        long installation = 42L;
        store.upsertPipelineRun(store.upsertProject(REPO, installation),
                new WorkflowRunMessage("draft-fixture", installation, REPO, run, 1, sha,
                        "main", null, "completed", "success", null, IMAGE, "push"));
        long auditId = auditStore.createRunIfAbsent("draft-fixture", REPO, run, 1,
                OrchestratorState.TESTING, "cloud", "fixture").orElseThrow();
        String branch = "ai/fix-" + auditId;
        auditStore.recordTransition(auditId, OrchestratorState.TESTING, OrchestratorEvent.TEST_FAILED,
                OrchestratorState.TRIAGING, "test", "failed",
                "{\"output\":{\"failures\":[{\"error\":\"Incorrect reset at app/src/App.tsx:4\"}]}}");
        auditStore.recordTransition(auditId, OrchestratorState.TRIAGING, OrchestratorEvent.TRIAGE_APP_BUG,
                OrchestratorState.ROLLING_BACK, "triage", "ok", """
                {"fix_eligibility":{"eligible":true,"file":"app/src/App.tsx","branch":"%s"}}
                """.formatted(branch));
        var registry = new RepoRegistry(Path.of("config/repos.yml"));
        var worker = new FixProposalWorker(proposals, registry, agents, github);
        worker.processNext();
        verifyNoInteractions(agents, github);

        auditStore.recordTransition(auditId, OrchestratorState.ROLLING_BACK, OrchestratorEvent.ROLLBACK_SUCCEEDED,
                OrchestratorState.NEEDS_HUMAN, "deploy", "ok", "{}");
        var target = new GitHubApiClient.FixTarget(registry.find(REPO).orElseThrow(), auditId, sha, branch, "app/src/App.tsx");
        var source = new GitHubApiClient.FixSource("55".repeat(20), "100644", "return 2;\n");
        when(github.readFixSource(installation, target)).thenReturn(source);
        when(agents.call(eq("fix"), any())).thenReturn(new AgentInvocationResult("fix", false, 0, json.readTree("""
                {"task_id":"fix-%s","status":"ok","summary":"reset to zero",
                "output":{"file":"app/src/App.tsx","old_text":"return 2;","new_text":"return 0;"}}
                """.formatted(auditId)), ""));
        when(github.prepareFixCommit(installation, target, source, "return 0;\n")).thenReturn(candidate);
        when(github.publishFix(installation, target, candidate)).thenThrow(new IllegalStateException("connection"))
                .thenReturn(new GitHubApiClient.FixPullRequest(81, "https://github.com/" + REPO + "/pull/81"));
        worker.processNext();
        assertEquals("pending", jdbc.sql("SELECT status FROM fix_proposal WHERE audit_id = :id")
                .param("id", auditId).query(String.class).single());
        jdbc.sql("UPDATE fix_proposal SET available_at = now() WHERE audit_id = :id").param("id", auditId).update();
        worker.processNext();
        worker.processNext();
        assertEquals("FIX_PR_PENDING", jdbc.sql("SELECT state FROM orchestrator_run WHERE id = :id")
                .param("id", auditId).query(String.class).single());
        assertEquals(81, jdbc.sql("SELECT pr_number FROM fix_proposal WHERE audit_id = :id")
                .param("id", auditId).query(Integer.class).single());
        verify(agents).call(eq("fix"), any());
        verify(github).prepareFixCommit(installation, target, source, "return 0;\n");
        verify(github, times(2)).publishFix(installation, target, candidate);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void notifiesOnlyAfterDeployFixPublicationResolves(boolean publishes) {
        String sha = "56".repeat(20);
        String candidate = "57".repeat(20);
        long run = publishes ? 1008 : 1009;
        long installation = 42L;
        store.upsertPipelineRun(store.upsertProject(REPO, installation),
                new WorkflowRunMessage("deploy-fix-fixture-" + run, installation, REPO, run, 1, sha,
                        "main", null, "completed", "success", null, IMAGE, "push"));
        long auditId = auditStore.createRunIfAbsent("deploy-fix-fixture-" + run, REPO, run, 1,
                OrchestratorState.DEPLOYING, "cloud", "fixture").orElseThrow();
        var failure = json.createObjectNode();
        failure.putObject("output").put("log", "Missing setting at app/src/App.tsx:4\nUnrelated diagnostic");
        auditStore.recordTransition(auditId, OrchestratorState.DEPLOYING, OrchestratorEvent.DEPLOY_FAILED,
                OrchestratorState.FAILED, "deploy", "failed", failure.toString());
        assertEquals(List.of(), alertEvents(run));
        when(agents.call(eq("analyzer"), any())).thenAnswer(call -> {
            AgentTask task = call.getArgument(1);
            var reply = json.createObjectNode().put("task_id", task.taskId())
                    .put("status", "ok").put("summary", "Missing setting");
            reply.putObject("output").put("stage", "deploy").put("error_type", "deploy")
                    .put("cause_code", "missing_config").put("reason", "Missing setting in app")
                    .putArray("evidence_lines").add(1);
            return new AgentInvocationResult("analyzer", false, 0, reply, "");
        });
        new FailureAnalyzer(analyses, agents, completion).processNext();
        assertEquals(List.of(), alertEvents(run));

        var registry = new RepoRegistry(Path.of("config/repos.yml"));
        String branch = "ai/fix-" + auditId;
        var target = new GitHubApiClient.FixTarget(registry.find(REPO).orElseThrow(), auditId, sha, branch, "app/src/App.tsx");
        var source = new GitHubApiClient.FixSource("58".repeat(20), "100644", "const enabled = false;\n");
        when(github.readFixSource(installation, target)).thenReturn(source);
        when(agents.call(eq("fix"), any())).thenAnswer(call -> {
            AgentTask task = call.getArgument(1);
            assertEquals("Missing setting at app/src/App.tsx:4", task.input().get("failure"));
            return new AgentInvocationResult("fix", false, 0, json.readTree("""
                    {"task_id":"%s","status":"ok","summary":"Enable required setting",
                    "output":{"file":"app/src/App.tsx","old_text":"enabled = false","new_text":"enabled = true"}}
                    """.formatted(task.taskId())), "");
        });
        when(github.prepareFixCommit(installation, target, source, "const enabled = true;\n")).thenReturn(candidate);
        var publication = when(github.publishFix(installation, target, candidate))
                .thenThrow(new IllegalStateException("connection"));
        if (publishes) {
            publication.thenReturn(new GitHubApiClient.FixPullRequest(82, "https://github.com/" + REPO + "/pull/82"));
        }
        var fixWorker = new FixProposalWorker(proposals, registry, agents, github);
        fixWorker.processNext();
        assertEquals(List.of(), alertEvents(run));
        jdbc.sql("UPDATE fix_proposal SET available_at = now() WHERE audit_id = :id").param("id", auditId).update();
        fixWorker.processNext();
        fixWorker.processNext();
        assertEquals(List.of(publishes ? "FIX_PR_OPENED" : "FIX_PROPOSAL_FAILED"), alertEvents(run));
        assertEquals(publishes ? "FIX_PR_PENDING" : "NEEDS_HUMAN", jdbc.sql("SELECT state FROM orchestrator_run WHERE id = :id")
                .param("id", auditId).query(String.class).single());
        verify(agents).call(eq("fix"), any());
    }

    @Test
    void countsTheSameCauseOncePerRunWithinTheRequestedRepoAndWindow() {
        var from = OffsetDateTime.parse("2026-12-01T00:00:00+07:00");
        var until = from.plusDays(1);
        insertAnalysis(REPO, 1001, 1, from, "ok");
        insertAnalysis(REPO, 1001, 2, from.plusHours(1), "ok");
        insertAnalysis(REPO, 1002, 1, from.plusHours(2), "ok");
        insertAnalysis(REPO, 1003, 1, until, "ok");
        insertAnalysis(REPO, 1004, 1, from.minusSeconds(1), "ok");
        insertAnalysis(REPO, 1005, 1, from.plusHours(3), "failed");
        insertAnalysis("other/repo", 1006, 1, from.plusHours(4), "ok");

        assertEquals(List.of(new FailureStatistics.Cause("ci", "package_resolution", 2, 1002, 1, null)),
                new FailureStatistics(jdbc).topCauses(REPO, from, until));
    }

    private void insertAnalysis(String repo, long run, int attempt, OffsetDateTime created, String status) {
        String sha = "29".repeat(20);
        var message = new WorkflowRunMessage("fixture", 42L, repo, run, attempt, sha,
                "main", null, "completed", "failure", null, PLAYWRIGHT, "push");
        long pipelineRun = store.upsertPipelineRun(store.upsertProject(repo, 42L), message);
        jdbc.sql("""
                INSERT INTO failure_analysis
                    (pipeline_run_id, head_sha, stage, evidence, status, error_type, cause_code, created_at)
                VALUES (:run, :sha, 'ci', '[]', :status, 'dependency', 'package_resolution', :created)
                """).param("run", pipelineRun).param("sha", sha).param("status", status).param("created", created)
                .update();
    }

    private void sendSignedRun(long id, int attempt, String sha, String path, String conclusion) throws Exception {
        byte[] body = json.writeValueAsBytes(Map.of("action", "completed", "repository", Map.of("full_name", REPO),
                "installation", Map.of("id", 42), "workflow_run", Map.of("id", id, "run_attempt", attempt,
                        "head_sha", sha, "head_branch", "main", "event", "push", "path", path,
                        "status", "completed", "conclusion", conclusion)));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        assertEquals(202, webhook.receive("workflow_run", "test-delivery-" + id + "-" + attempt,
                "sha256=" + HexFormat.of().formatHex(mac.doFinal(body)), body).getStatusCode().value());
    }

    private void sendPush(String branch, String sha, String before) throws Exception {
        byte[] body = json.writeValueAsBytes(Map.of("ref", "refs/heads/" + branch, "before", before, "after", sha,
                "repository", Map.of("full_name", REPO), "installation", Map.of("id", 42)));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        assertEquals(202, webhook.receive("push", "push-delivery",
                "sha256=" + HexFormat.of().formatHex(mac.doFinal(body)), body).getStatusCode().value());
    }

    private List<String> gateReasons(long run) {
        return jdbc.sql("""
                        SELECT g.reason FROM orchestrator_gate_check g JOIN pipeline_run r ON r.id = g.pipeline_run_id
                        WHERE r.github_run_id = :run ORDER BY g.reason
                        """).param("run", run).query(String.class).list();
    }

    private void send(long run, int attempt, String sha, String path, String result) {
        send(run, attempt, sha, REPO, "main", "push", path, result);
    }

    private void send(long run, int attempt, String sha, String repo, String branch, String event,
                      String path, String result) {
        worker.handle(json.writeValueAsString(new WorkflowRunMessage("delivery", 42L, repo, run, attempt,
                sha, branch, null, "completed", result, null, path, event)));
    }

    private int storedRuns(long run) {
        return jdbc.sql("SELECT count(*) FROM pipeline_run WHERE github_run_id = :run")
                .param("run", run).query(Integer.class).single();
    }

    private int orchestrationRuns(long run) {
        return jdbc.sql("SELECT count(*) FROM orchestrator_run WHERE github_run_id = :run")
                .param("run", run).query(Integer.class).single();
    }
}
