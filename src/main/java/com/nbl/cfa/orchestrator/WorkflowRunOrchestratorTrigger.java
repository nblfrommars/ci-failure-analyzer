package com.nbl.cfa.orchestrator;

import java.util.Locale;
import java.util.List;
import java.util.Map;

import com.nbl.cfa.github.GitHubApiClient;
import com.nbl.cfa.persistence.PipelineStore;
import com.nbl.cfa.repo.RepoConfig;
import com.nbl.cfa.repo.RepoRegistry;
import com.nbl.cfa.webhook.WorkflowRunMessage;
import com.nbl.cfa.webhook.PushMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Chỉ khởi động deploy khi cả Playwright và image CI đã xanh trên cùng SHA. */
@Service
@ConditionalOnProperty(name = "cfa.orchestrator.enabled", havingValue = "true")
public class WorkflowRunOrchestratorTrigger {

    private final OrchestratorCoordinator coordinator;
    private final OrchestratorPipeline pipeline;
    private final RepoRegistry repoRegistry;
    private final PipelineStore store;
    private final GitHubApiClient github;
    private final String imageWorkflowPath;
    private final String playwrightWorkflowPath;
    private final String llmModel;
    public WorkflowRunOrchestratorTrigger(
            OrchestratorCoordinator coordinator,
            OrchestratorPipeline pipeline,
            RepoRegistry repoRegistry,
            PipelineStore store,
            GitHubApiClient github,
            @Value("${cfa.orchestrator.image-workflow-path:.github/workflows/build-image.yml}") String imageWorkflowPath,
            @Value("${cfa.orchestrator.playwright-workflow-path:.github/workflows/playwright.yml}") String playwrightWorkflowPath,
            @Value("${cfa.llm.model:qwen3:4b}") String llmModel) {
        if (imageWorkflowPath.isBlank() || playwrightWorkflowPath.isBlank()
                || imageWorkflowPath.equals(playwrightWorkflowPath)) {
            throw new IllegalArgumentException("Đường dẫn workflow Playwright và build image phải khác nhau");
        }
        this.coordinator = coordinator;
        this.pipeline = pipeline;
        this.repoRegistry = repoRegistry;
        this.store = store;
        this.github = github;
        this.imageWorkflowPath = imageWorkflowPath;
        this.playwrightWorkflowPath = playwrightWorkflowPath;
        this.llmModel = llmModel;
    }

    public void handleSuccessfulRun(WorkflowRunMessage message) {
        if ("push".equals(message.workflowEvent()) && "completed".equals(message.status())
                && "success".equals(message.conclusion())
                && (imageWorkflowPath.equals(message.workflowPath()) || playwrightWorkflowPath.equals(message.workflowPath()))) {
            evaluateHead(message.repoFullName(), message.headBranch(), message.headSha());
        }
    }

    public void handlePush(PushMessage push) {
        evaluateHead(push.repoFullName(), push.branch(), push.after());
    }

    private void evaluateHead(String repoName, String branch, String headSha) {
        RepoConfig repo = repoRegistry.find(repoName).orElse(null);
        if (repo == null || !repo.enabled()
                || !repo.features().deploy() || !repo.features().test() || !repo.features().triage()
                || !repo.test().baseBranch().equals(branch)
                || branch.startsWith("ai/tests-")
                || headSha == null || !headSha.matches("[0-9a-fA-F]{40}")) {
            return;
        }

        String sha = headSha.toLowerCase(Locale.ROOT);
        store.findDeployableImageRun(repoName, branch, sha,
                        playwrightWorkflowPath, imageWorkflowPath)
                .ifPresent(imageRun -> filterChanges(repo, branch, sha, imageRun));
    }

    private void filterChanges(RepoConfig repo, String branch, String sha, PipelineStore.ImageRun imageRun) {
        var push = store.findPushRange(repo.repoFullName(), branch, sha).orElse(null);
        if (push == null) {
            store.recordGateCheck(imageRun.pipelineRunId(), "PUSH_RANGE_MISSING");
            return;
        }
        if (push.ambiguous() || push.installationId() == null || push.before().equals("0".repeat(40))) {
            store.recordGateCheck(imageRun.pipelineRunId(), "PUSH_RANGE_UNVERIFIABLE");
            return;
        }
        List<GitHubApiClient.ChangedFile> files;
        try {
            files = github.compareFiles(push.installationId(), repo.repoFullName(), push.before(), sha);
        } catch (RuntimeException e) {
            store.recordGateCheck(imageRun.pipelineRunId(), "COMPARE_UNAVAILABLE_OR_INCOMPLETE");
            return;
        }
        String appDirectory = repo.test().appDir() + "/";
        String generated = appDirectory + repo.test().aiTestsDir() + "/";
        if (!files.isEmpty() && files.stream().allMatch(file -> file.path().startsWith(generated)
                && (file.previousPath().isEmpty() || file.previousPath().startsWith(generated)))) {
            store.recordGateCheck(imageRun.pipelineRunId(), "GENERATED_TESTS_ONLY");
            return;
        }
        startPipeline(repo, sha, imageRun, push.installationId(), TestChangeContext.from(files, appDirectory, generated));
    }

    private void startPipeline(RepoConfig repo, String sha, PipelineStore.ImageRun imageRun, long installationId,
                               TestChangeContext changes) {
        String taskId = "run-" + imageRun.runId() + "-" + imageRun.attempt();
        String image = repo.deploy().imageRepository() + ":sha-" + sha;
        AgentTask task = new AgentTask(taskId, "deploy", Map.of(
                "tag", image,
                "env", "staging",
                "staging_url", repo.deploy().stagingUrl(),
                "repo_full_name", repo.repoFullName(),
                "github_run_id", imageRun.runId(),
                "run_attempt", imageRun.attempt()));

        var context = coordinator.startIfAbsent(task, repo.repoFullName(),
                imageRun.runId(), imageRun.attempt(), repo.llmProfile(), llmModel);
        if (context.isEmpty()) {
            return;
        }
        AgentTask testTask = new AgentTask(taskId + "-test", "test", Map.of(
                "action", "generate_and_validate",
                "repo_full_name", repo.repoFullName(),
                "staging_url", repo.deploy().stagingUrl(),
                "head_sha", sha,
                "changed_files", changes.changedFiles(),
                "diff_summary", changes.diffSummary(),
                "existing_tests", TestInventory.list(repo.test()),
                "github_run_id", imageRun.runId(),
                "run_attempt", imageRun.attempt()));
        AgentTask triageTask = new AgentTask(taskId + "-triage", "triage", Map.of(
                "repo_full_name", repo.repoFullName(),
                "run_id", imageRun.runId(),
                "run_attempt", imageRun.attempt()));
        AgentTask rollbackTask = new AgentTask(taskId + "-rollback", "deploy", Map.of(
                "action", "rollback", "env", "staging", "repo_full_name", repo.repoFullName()));
        AgentTask healTask = new AgentTask(taskId + "-heal", "test", Map.of(
                "action", "heal", "heal_round", 1, "max_heal_rounds", 3,
                "repo_full_name", repo.repoFullName(), "installation_id", installationId,
                "github_run_id", imageRun.runId()));

        pipeline.run(context.orElseThrow(), task, testTask, triageTask, rollbackTask, healTask);
    }
}
