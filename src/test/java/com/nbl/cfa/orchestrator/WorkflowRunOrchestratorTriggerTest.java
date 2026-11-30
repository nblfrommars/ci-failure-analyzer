package com.nbl.cfa.orchestrator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.nbl.cfa.webhook.WorkflowRunMessage;
import com.nbl.cfa.github.GitHubApiClient;
import com.nbl.cfa.persistence.PipelineStore;
import com.nbl.cfa.repo.RepoConfig;
import com.nbl.cfa.repo.RepoRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.List;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import tools.jackson.databind.json.JsonMapper;

class WorkflowRunOrchestratorTriggerTest {

    private static final String REPO = "nblfrommars/ci-sandbox";
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";

    @Mock
    private OrchestratorPipeline pipeline;

    @Mock
    private OrchestratorAuditStore auditStore;

    @Mock
    private PipelineStore store;

    @Mock
    private GitHubApiClient github;

    private OrchestratorCoordinator coordinator;

    private WorkflowRunOrchestratorTrigger trigger;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        when(auditStore.createRunIfAbsent(any(), any(), any(), any(), any(), any(), any())).thenReturn(Optional.of(10L));
        coordinator = new OrchestratorCoordinator(null, new OrchestratorStateMachine(),
                auditStore, JsonMapper.builder().build());
        trigger = new WorkflowRunOrchestratorTrigger(
                coordinator, pipeline, new RepoRegistry(java.nio.file.Path.of("config/repos.yml")), store, github,
                ".github/workflows/build-image.yml", ".github/workflows/playwright.yml", "particle-ai/particle-1:free");
    }

    @Test
    void inventoryListsManualAndGeneratedSpecsWithoutExposingSensitiveNames(@TempDir Path checkout)
            throws IOException {
        Path app = Files.createDirectories(checkout.resolve("app"));
        Files.createFile(Files.createDirectories(app.resolve("tests")).resolve("counter.spec.ts"));
        Files.createFile(Files.createDirectories(app.resolve("e2e/tests/ai-generated")).resolve("reset.spec.ts"));
        Files.createFile(app.resolve("tests/helper.ts"));
        Files.createFile(app.resolve("tests/password-reset.spec.ts"));

        assertEquals(List.of("e2e/tests/ai-generated/reset.spec.ts", "tests/counter.spec.ts"),
                TestInventory.list(new RepoConfig.Test(checkout, "app", "e2e/tests/ai-generated", "main")));
    }

    @Test
    void successfulDemoRunStartsDeployAndUsesCommitShaImage() {
        WorkflowRunMessage message = message(REPO, "success", SHA, "main", ".github/workflows/playwright.yml", "push");
        when(store.findDeployableImageRun(REPO, "main", SHA,
                ".github/workflows/playwright.yml", ".github/workflows/build-image.yml"))
                .thenReturn(Optional.of(new PipelineStore.ImageRun(7L, 456L, 2)));
        String before = "a".repeat(40);
        when(store.findPushRange(REPO, "main", SHA)).thenReturn(Optional.of(new PipelineStore.PushRange(before, false, 99L)));
        when(github.compareFiles(99L, REPO, before, SHA))
                .thenReturn(List.of(new GitHubApiClient.ChangedFile("app/.env.local", "", "modified", 3, 1),
                        new GitHubApiClient.ChangedFile("app/src/App.tsx", "app/src/Counter.tsx", "renamed", 11, 2)));
        OrchestratorContext context = new OrchestratorContext(
                10L, new OrchestratorRun("run-456-2", OrchestratorState.RECEIVED));
        trigger.handleSuccessfulRun(message);

        ArgumentCaptor<AgentTask> deployTask = ArgumentCaptor.forClass(AgentTask.class);
        ArgumentCaptor<AgentTask> testTask = ArgumentCaptor.forClass(AgentTask.class);
        verify(pipeline).run(eq(context), deployTask.capture(), testTask.capture(),
                any(AgentTask.class), any(AgentTask.class), any(AgentTask.class));
        assertEquals(new AgentTask("run-456-2", "deploy", java.util.Map.of(
                "tag", "ghcr.io/nblfrommars/ci-sandbox:sha-" + SHA,
                "env", "staging", "staging_url", "http://127.0.0.1:5173", "repo_full_name", REPO,
                "github_run_id", 456L, "run_attempt", 2)), deployTask.getValue());
        var testInput = testTask.getValue().input();
        assertEquals(SHA, testInput.get("head_sha"));
        assertEquals(List.of("app/src/App.tsx"), testInput.get("changed_files"));
        assertTrue(testInput.get("existing_tests") instanceof List<?>);
        String summary = testInput.get("diff_summary").toString();
        assertTrue(summary.contains("renamed app/src/Counter.tsx -> app/src/App.tsx (+11/-2)"));
        assertFalse(summary.contains(".env.local"));
    }

    @Test
    void ignoresNonDemoOrNonSuccessfulRuns() {
        trigger.handleSuccessfulRun(message("other/repo", "success", SHA));
        trigger.handleSuccessfulRun(message(REPO, "failure", SHA));
        trigger.handleSuccessfulRun(message(REPO, "success", "bad-sha"));

        verify(auditStore, never()).createRunIfAbsent(any(), any(), any(), any(), any(), any(), any());
    }

    private WorkflowRunMessage message(String repo, String conclusion, String sha) {
        return message(repo, conclusion, sha, "main", ".github/workflows/build-image.yml", "push");
    }

    @Test
    void waitsForOtherWorkflowAndIgnoresRunsOutsideTheBaseBranchOrPushEvent() {
        trigger.handleSuccessfulRun(message(REPO, "success", SHA, "main",
                ".github/workflows/playwright.yml", "push"));
        trigger.handleSuccessfulRun(message(REPO, "success", SHA, "feature",
                ".github/workflows/build-image.yml", "push"));
        trigger.handleSuccessfulRun(message(REPO, "success", SHA, "main",
                ".github/workflows/build-image.yml", "pull_request"));

        verify(auditStore, never()).createRunIfAbsent(any(), any(), any(), any(), any(), any(), any());
    }

    private WorkflowRunMessage message(String repo, String conclusion, String sha, String branch,
                                       String path, String event) {
        return new WorkflowRunMessage(
                "delivery-1", 99L, repo, 123L, 1, sha, branch, 7,
                "completed", conclusion, "https://github.com/" + repo + "/actions/runs/123", path, event);
    }
}
