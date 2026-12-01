package com.nbl.cfa.orchestrator;

import com.nbl.cfa.github.GitHubApiClient;
import com.nbl.cfa.github.GitHubApiClient.FixTarget;
import com.nbl.cfa.repo.RepoRegistry;
import com.nbl.cfa.worker.LogCleaner;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "cfa.orchestrator.enabled", havingValue = "true")
public class FixProposalWorker {

    private final FixProposalStore store;
    private final RepoRegistry registry;
    private final OpenClawAgentClient agents;
    private final GitHubApiClient github;

    public FixProposalWorker(FixProposalStore store, RepoRegistry registry, OpenClawAgentClient agents,
                             GitHubApiClient github) {
        this.store = store;
        this.registry = registry;
        this.agents = agents;
        this.github = github;
    }

    @Scheduled(fixedDelay = 5000)
    public void processNext() {
        store.enqueueCandidates();
        store.claim().ifPresent(this::process);
    }

    private void process(FixProposalStore.Job job) {
        var repo = registry.find(job.repo()).orElse(null);
        if (repo == null || repo.test() == null || job.installationId() == null || job.installationId() < 1
                || !repo.test().baseBranch().equals(job.baseBranch()) || !"NEEDS_HUMAN".equals(job.auditState())
                || job.evidence().isBlank()) {
            stop(job, "fix_context_unverified");
            return;
        }
        FixTarget target;
        try {
            target = new FixTarget(repo, job.auditId(), job.baseSha(), job.branch(), job.file());
        } catch (IllegalArgumentException e) {
            stop(job, "fix_policy_rejected");
            return;
        }
        String sha = job.commitSha();
        if (sha == null) {
            try {
                var source = github.readFixSource(job.installationId(), target);
                String candidate = propose(job.auditId(), 1, job.file(), job.baseSha(), source.content(), job.evidence());
                sha = github.prepareFixCommit(job.installationId(), target, source, candidate);
            } catch (RuntimeException e) {
                stop(job, "fix_proposal_unavailable");
                return;
            }
            if (!store.rememberCommit(job, sha)) {
                return;
            }
        }
        GitHubApiClient.FixPullRequest pr;
        try {
            pr = github.publishFix(job.installationId(), target, sha);
        } catch (RuntimeException e) {
            if (job.attempts() < 2) {
                store.retryPublication(job);
            } else {
                stop(job, "fix_publication_unverified");
            }
            return;
        }
        store.finish(job, sha, pr.number(), pr.url(), "draft_opened");
    }

    String propose(long auditId, int round, String file, String sha, String source, String evidence) {
        if (containsSensitiveText(source)) {
            throw new IllegalStateException("Fix source contains sensitive text");
        }
        var task = new AgentTask("fix-" + auditId + (round == 1 ? "" : "-" + round), "fix", Map.of(
                "file", file, "base_sha", sha, "source", source,
                "failure", LogCleaner.truncateTail(LogCleaner.redactSensitive(evidence), 2500)));
        var result = agents.call("fix", task);
        JsonNode reply = result.payload();
        if (result.timedOut() || result.exitCode() != 0 || reply == null
                || !task.taskId().equals(reply.path("task_id").asText()) || !"ok".equals(reply.path("status").asText())
                || reply.size() != 4 || !reply.path("summary").isTextual()) {
            throw new IllegalStateException("Invalid Fix Agent reply");
        }
        JsonNode output = reply.path("output");
        if (!output.isObject() || output.size() != 3 || !file.equals(output.path("file").asText())
                || !output.path("old_text").isTextual() || !output.path("new_text").isTextual()) {
            throw new IllegalStateException("Fix Agent reply changes an unapproved path");
        }
        return applyReplacement(source, output.path("old_text").asText(), output.path("new_text").asText());
    }

    static String applyReplacement(String source, String before, String after) {
        if (before.isBlank() || after.isBlank() || before.strip().equals(after.strip())
                || before.length() > 2400 || after.length() > 2400
                || before.lines().count() > 40 || after.lines().count() > 40 || containsSensitiveText(after)
                || after.chars().anyMatch(c -> c < 32 && c != '\t' && c != '\r' && c != '\n')) {
            throw new IllegalArgumentException("Fix must be a small replacement");
        }
        int start = source.indexOf(before);
        if (start < 0 || source.indexOf(before, start + 1) >= 0) {
            throw new IllegalArgumentException("Fix anchor must match exactly once");
        }
        return source.substring(0, start) + after + source.substring(start + before.length());
    }

    private static boolean containsSensitiveText(String text) {
        return !LogCleaner.normalize(text).equals(LogCleaner.redactSensitive(text));
    }

    private void stop(FixProposalStore.Job job, String reason) {
        store.finish(job, null, null, null, reason);
    }
}
