package com.nbl.cfa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.nbl.cfa.github.GitHubApiClient;
import com.nbl.cfa.messaging.RabbitConfig;
import com.nbl.cfa.orchestrator.OrchestratorAuditStore;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = "cfa.telegram.enabled=false")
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
    @Autowired private JsonMapper json;

    private WorkflowRunWorker worker;
    private OrchestratorPipeline pipeline;
    private GitHubApiClient github;
    private GitHubWebhookController webhook;

    @BeforeEach
    void wireWorker() {
        pipeline = mock(OrchestratorPipeline.class);
        github = mock(GitHubApiClient.class);
        var coordinator = new OrchestratorCoordinator(null, new OrchestratorStateMachine(), auditStore, json);
        var trigger = new WorkflowRunOrchestratorTrigger(coordinator, pipeline,
                new RepoRegistry(Path.of("config/repos.yml")), store, github, IMAGE, PLAYWRIGHT, "test-model");
        var factory = new StaticListableBeanFactory(Map.of("trigger", trigger));
        worker = new WorkflowRunWorker(json, store, github, null,
                factory.getBeanProvider(WorkflowRunOrchestratorTrigger.class));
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
