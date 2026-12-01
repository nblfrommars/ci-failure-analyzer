package com.nbl.cfa.orchestrator;

import com.nbl.cfa.github.GitHubApiClient;
import com.nbl.cfa.github.GitHubApiClient.FixTarget;
import com.nbl.cfa.repo.RepoConfig;
import com.nbl.cfa.repo.RepoRegistry;
import com.nbl.cfa.worker.LogCleaner;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Component
@ConditionalOnProperty(name = "cfa.orchestrator.enabled", havingValue = "true")
class FixValidationWorker {
    private static final int MAX_ROUNDS = 3;

    private final FixValidationStore store;
    private final RepoRegistry registry;
    private final GitHubApiClient github;
    private final FixProposalWorker proposals;
    private final FixStaging staging;
    private final OrchestratorPipeline pipeline;
    private final OpenClawAgentClient agents;
    private final JsonMapper json;
    private final String playwrightWorkflow;
    private final String imageWorkflow;

    FixValidationWorker(FixValidationStore store, RepoRegistry registry, GitHubApiClient github,
                        FixProposalWorker proposals, FixStaging staging, OrchestratorPipeline pipeline,
                        OpenClawAgentClient agents, JsonMapper json,
                        @Value("${cfa.orchestrator.playwright-workflow-path}") String playwrightWorkflow,
                        @Value("${cfa.orchestrator.image-workflow-path}") String imageWorkflow) {
        this.store = store;
        this.registry = registry;
        this.github = github;
        this.proposals = proposals;
        this.staging = staging;
        this.pipeline = pipeline;
        this.agents = agents;
        this.json = json;
        this.playwrightWorkflow = playwrightWorkflow;
        this.imageWorkflow = imageWorkflow;
    }

    @Scheduled(fixedDelay = 5000)
    void processNext() {
        registry.fixRepos().forEach(repo -> store.enqueue(repo, playwrightWorkflow, imageWorkflow));
        store.claim().ifPresent(this::validate);
    }

    private void validate(FixValidationStore.Job job) {
        ObjectNode audit = json.createObjectNode().put("pr_number", job.pr()).put("pr_url", job.prUrl())
                .put("head_sha", job.sha()).put("base_sha", job.baseSha()).put("branch", job.branch())
                .put("fix_round", job.round()).put("source", job.source()).put("file", job.file());
        if (job.playwrightRun() != null) {
            audit.put("playwright_run_id", job.playwrightRun()).put("playwright_conclusion", job.playwrightResult());
        }
        if (job.imageRun() != null) {
            audit.put("image_run_id", job.imageRun()).put("image_conclusion", job.imageResult());
        }
        var repo = registry.fixRepos().stream()
                .filter(r -> r.repoFullName().equals(job.repo()) && r.test().baseBranch().equals(job.baseBranch()))
                .findFirst().orElse(null);
        if (repo == null || job.installationId() == null || job.installationId() < 1) {
            stop(job, "fix_registry_scope_changed", audit);
            return;
        }
        FixTarget target;
        try {
            target = new FixTarget(repo, job.auditId(), job.baseSha(), job.branch(), job.file());
        } catch (IllegalArgumentException e) {
            stop(job, "fix_policy_rejected", audit);
            return;
        }
        String image = repo.deploy().imageRepository() + ":sha-" + job.sha();
        audit.put("tested_image", image);
        if (job.nextSha() != null) {
            publishRetry(job, target, job.nextSha(), audit);
            return;
        }
        if (job.baseline() == null && !ciStillCurrent(job)) {
            store.discardStaleClaim(job);
            return;
        }
        var outcome = job.ciPassed() || job.baseline() != null
                ? validateStaging(job, target, image, audit)
                : validateCiFailure(job, target);
        audit.put("stage", outcome.stage()).put("evidence", outcome.evidence());
        if ("passed".equals(outcome.status())) {
            store.finish(job, "review", "staging_e2e_passed", audit);
        } else if ("retryable".equals(outcome.status())) {
            retry(job, target, outcome, audit);
        } else {
            stop(job, outcome.status(), audit);
        }
    }

    private Outcome validateCiFailure(FixValidationStore.Job job, FixTarget target) {
        try {
            github.requireFixPullRequest(job.installationId(), target, job.pr(), job.sha());
        } catch (RuntimeException e) {
            return new Outcome("fix_pr_unverified", "ci", "");
        }
        String evidence = clean(job.ciEvidence());
        boolean diagnostic = evidence.lines().anyMatch(line -> {
            String lower = line.toLowerCase(Locale.ROOT);
            return FixEligibility.references(line, job.file())
                    && List.of("error ts", "syntaxerror", "typeerror", "compilation failed", "eslint", "compile error")
                    .stream().anyMatch(lower::contains);
        });
        return new Outcome(diagnostic ? "retryable" : "ci_failure_needs_human", "ci", evidence);
    }

    private Outcome validateStaging(FixValidationStore.Job job, FixTarget target, String image, ObjectNode audit) {
        synchronized (pipeline) {
            RepoConfig repo = target.repo();
            String baseline = job.baseline();
            String spec = testPath(job, repo);
            boolean staged = baseline != null;
            Outcome outcome;
            try {
                github.requireFixPullRequest(job.installationId(), target, job.pr(), job.sha());
                if (!ciStillCurrent(job) || !job.ciPassed()) {
                    outcome = new Outcome("fix_ci_changed", "ci", "");
                } else if (spec == null) {
                    outcome = new Outcome("fix_spec_unavailable", "e2e", "");
                } else {
                    if (baseline == null) {
                        baseline = staging.snapshot(repo, image);
                        if (!isImage(repo, baseline) || image.equals(baseline) || !store.saveBaseline(job, baseline)) {
                            return new Outcome("fix_baseline_unverified", "deploy", "");
                        }
                        staged = true;
                    }
                    audit.put("baseline_image", baseline).put("test_path", spec);
                    outcome = deployAndTest(job, repo, spec, image, baseline);
                }
            } catch (IOException | RuntimeException e) {
                outcome = new Outcome("fix_validation_unavailable", "staging", "");
            }
            if (staged) {
                boolean restored;
                try {
                    restored = staging.restore(repo, image, baseline);
                } catch (IOException | RuntimeException e) {
                    restored = false;
                }
                audit.put("baseline_image", baseline).put("staging_restored", restored);
                if (!restored) {
                    return new Outcome("fix_rollback_unverified", "rollback", outcome.evidence());
                }
            }
            if ("passed".equals(outcome.status())) {
                try {
                    github.requireFixPullRequest(job.installationId(), target, job.pr(), job.sha());
                    if (!ciStillCurrent(job)) {
                        return new Outcome("fix_ci_changed", "ci", outcome.evidence());
                    }
                } catch (RuntimeException e) {
                    return new Outcome("fix_pr_unverified", "e2e", outcome.evidence());
                }
            }
            return outcome;
        }
    }

    private Outcome deployAndTest(FixValidationStore.Job job, RepoConfig repo, String spec, String image, String baseline)
            throws IOException {
        JsonNode deployed = staging.deploy(repo, image, baseline);
        if (!deployed.path("ok").asBoolean(false) || !image.equals(deployed.path("image").asText())
                || !"healthy".equals(deployed.path("health").asText())
                || !repo.deploy().stagingUrl().equals(deployed.path("url").asText())) {
            String log = clean(deployed.path("log").asText("") + "\n" + deployed.path("error").asText(""));
            boolean repairable = log.lines().anyMatch(line -> FixEligibility.references(line, job.file())
                    && List.of("missing config", "healthcheck failed", "health check failed").stream()
                    .anyMatch(line.toLowerCase(Locale.ROOT)::contains));
            return new Outcome(repairable ? "retryable" : "fix_deploy_failed", "deploy", log);
        }
        JsonNode test = staging.test(repo, spec, image);
        if (!image.equals(test.path("tested_image").asText())
                || !repo.deploy().stagingUrl().equals(test.path("staging_url").asText())) {
            return new Outcome("fix_test_context_unverified", "e2e", "");
        }
        if ("passed".equals(test.path("status").asText()) && test.path("ok").asBoolean(false)
                && test.path("exit_code").isIntegralNumber() && test.path("exit_code").asInt() == 0
                && test.path("failed_titles").isArray() && test.path("failed_titles").isEmpty()) {
            return new Outcome("passed", "e2e", "");
        }
        var failures = json.createArrayNode();
        boolean pointsToFile = false;
        for (JsonNode message : test.path("failure_messages")) {
            String error = clean(message.asText(""));
            pointsToFile |= FixEligibility.references(error, job.file());
            failures.addObject().put("title", "Candidate Playwright failure").put("error", error);
        }
        String evidence = clean(failures.toString());
        boolean eligible = "failed".equals(test.path("status").asText()) && !failures.isEmpty()
                && pointsToFile && appBug(job, failures, spec);
        return new Outcome(eligible ? "retryable" : "fix_e2e_failed", "e2e", evidence);
    }

    private boolean appBug(FixValidationStore.Job job, JsonNode failures, String spec) {
        try {
            String id = "fix-triage-" + job.auditId() + "-" + job.round();
            var task = new AgentTask(id, "triage", Map.of("head_sha", job.sha(), "repo_full_name", job.repo(),
                    "test_path", spec, "failures", failures, "output_tail", clean(failures.toString())));
            var result = agents.call("triage", task);
            JsonNode reply = result.payload();
            return !result.timedOut() && result.exitCode() == 0 && reply != null
                    && id.equals(reply.path("task_id").asText()) && "ok".equals(reply.path("status").asText())
                    && "APP_BUG".equals(reply.path("output").path("verdict").asText());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void retry(FixValidationStore.Job job, FixTarget target, Outcome outcome, ObjectNode audit) {
        if (job.round() >= MAX_ROUNDS) {
            stop(job, "fix_round_limit", audit);
            return;
        }
        String next;
        try {
            var source = github.readFixCandidate(job.installationId(), target, job.pr(), job.sha());
            String candidate = proposals.propose(job.auditId(), job.round() + 1, job.file(), job.sha(),
                    source.content(), outcome.evidence());
            next = github.prepareFixRetry(job.installationId(), target, job.pr(), job.sha(), source, candidate);
        } catch (RuntimeException e) {
            stop(job, "fix_retry_proposal_unavailable", audit);
            return;
        }
        if (store.saveRetry(job, next, audit)) {
            publishRetry(job, target, next, audit);
        }
    }

    private void publishRetry(FixValidationStore.Job job, FixTarget target, String next, ObjectNode audit) {
        audit.put("next_sha", next).put("next_round", job.round() + 1);
        try {
            github.publishFixRetry(job.installationId(), target, job.pr(), job.sha(), next);
        } catch (RuntimeException e) {
            if (job.publishAttempts() < 2) {
                store.retryPublication(job);
            } else {
                stop(job, "fix_retry_publish_unverified", audit);
            }
            return;
        }
        store.advance(job, next, audit);
    }

    private String testPath(FixValidationStore.Job job, RepoConfig repo) {
        List<String> inventory = TestInventory.list(repo.test());
        if (job.testPath() != null) {
            return inventory.contains(job.testPath()) ? job.testPath() : null;
        }
        return "DEPLOY_NEEDS_HUMAN".equals(job.source()) ? inventory.stream()
                .filter(path -> path.startsWith("tests/")).findFirst().orElse(null) : null;
    }

    private boolean ciStillCurrent(FixValidationStore.Job job) {
        return store.ciStillCurrent(job, playwrightWorkflow, imageWorkflow);
    }

    private boolean isImage(RepoConfig repo, String image) {
        return image.matches(java.util.regex.Pattern.quote(repo.deploy().imageRepository()) + ":sha-[0-9a-f]{40}");
    }

    private String clean(String text) {
        return LogCleaner.truncateTail(LogCleaner.redactSensitive(text), 2400);
    }

    private void stop(FixValidationStore.Job job, String reason, ObjectNode audit) {
        store.finish(job, "needs_human", reason, audit);
    }

    private record Outcome(String status, String stage, String evidence) {}
}
