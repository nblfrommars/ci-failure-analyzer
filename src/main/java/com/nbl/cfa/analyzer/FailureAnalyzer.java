package com.nbl.cfa.analyzer;

import com.nbl.cfa.orchestrator.AgentInvocationResult;
import com.nbl.cfa.orchestrator.AgentTask;
import com.nbl.cfa.orchestrator.OpenClawAgentClient;
import com.nbl.cfa.worker.LogCleaner;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "cfa.analyzer.enabled", havingValue = "true", matchIfMissing = true)
public class FailureAnalyzer {

    private static final Map<String, Set<String>> CAUSES = Map.of(
            "test", Set.of("test_assertion", "test_timeout"), "build", Set.of("compiler_error", "bundle_error"),
            "dependency", Set.of("package_resolution", "lockfile_mismatch"),
            "config_env", Set.of("missing_config", "runtime_version"), "lint", Set.of("lint_violation"),
            "deploy", Set.of("registry_auth", "registry_pull", "docker_daemon", "healthcheck_failed",
                    "missing_config", "provider_rate_limit", "network_error"),
            "other", Set.of("runner_failure", "provider_rate_limit", "network_error"));

    private final FailureAnalysisStore store;
    private final OpenClawAgentClient agents;
    private final FailureAnalysisCompletion completion;

    public FailureAnalyzer(FailureAnalysisStore store, OpenClawAgentClient agents, FailureAnalysisCompletion completion) {
        this.store = store;
        this.agents = agents;
        this.completion = completion;
    }

    @Scheduled(fixedDelay = 2000)
    public void processNext() {
        store.claim().ifPresent(this::analyze);
    }

    private void analyze(FailureAnalysisStore.Job job) {
        if (!store.usesCloud(job.repo()) || job.evidence().isEmpty()) {
            finishWithoutEvidence(job, "needs_human",
                    job.evidence().isEmpty() ? "Không có log để phân loại." : "Repo chưa bật Gemini cho Analyzer.");
            return;
        }
        Map<String, Object> input = new HashMap<>(Map.of(
                "repo_full_name", job.repo(), "run_id", job.runId(), "run_attempt", job.attempt(),
                "head_sha", job.headSha(), "stage", job.stage(), "analysis_id", job.id()));
        if (job.auditId() != null) {
            input.put("audit_id", job.auditId());
        }
        String taskId = "analysis-" + job.id();
        AgentInvocationResult result;
        try {
            result = agents.call("analyzer", new AgentTask(taskId, "analyzer", Map.copyOf(input)));
        } catch (IllegalStateException e) {
            finishWithoutEvidence(job, "failed", "Không gọi được OpenClaw.");
            return;
        }
        if (result.timedOut() || result.exitCode() != 0 || result.payload() == null) {
            finishWithoutEvidence(job, "failed", result.timedOut() ? "OpenClaw quá thời gian chờ."
                    : "OpenClaw không trả kết quả dùng được.");
            return;
        }
        persist(job, taskId, result.payload());
    }

    private void persist(FailureAnalysisStore.Job job, String taskId, JsonNode reply) {
        String status = reply.path("status").asText("");
        JsonNode output = reply.path("output");
        String summary = cleanText(reply.path("summary"), 1000);
        if (!taskId.equals(reply.path("task_id").asText()) || !output.isObject() || reply.size() != 4
                || summary.isBlank()) {
            finishWithoutEvidence(job, "failed", "Phản hồi Analyzer sai hợp đồng.");
        } else if ("ok".equals(status) && saveClassification(job, output, summary)) {
            return;
        } else if (Set.of("needs_human", "failed").contains(status) && output.isEmpty()) {
            finishWithoutEvidence(job, status, summary);
        } else {
            finishWithoutEvidence(job, "failed", "Phản hồi Analyzer sai hợp đồng.");
        }
    }

    private boolean saveClassification(FailureAnalysisStore.Job job, JsonNode output, String summary) {
        String type = output.path("error_type").asText("");
        String cause = output.path("cause_code").asText("");
        String reason = cleanText(output.path("reason"), 500);
        JsonNode refs = output.path("evidence_lines");
        boolean deploy = "deploy".equals(job.stage());
        boolean hasFlaky = output.has("is_flaky");
        if (!job.stage().equals(output.path("stage").asText()) || deploy != "deploy".equals(type)
                || !CAUSES.containsKey(type) || !(CAUSES.get(type).contains(cause) || "unclassified".equals(cause))
                || reason.isBlank() || !refs.isArray() || refs.size() < 1 || refs.size() > 4
                || output.size() != (hasFlaky ? 6 : 5)
                || (hasFlaky && (deploy || !output.path("is_flaky").isBoolean()))) {
            return false;
        }
        List<Integer> lines = new ArrayList<>();
        for (JsonNode ref : refs) {
            int line = ref.asInt();
            if (!ref.isInt() || line < 1 || line > job.evidence().size() || lines.contains(line)) {
                return false;
            }
            lines.add(line);
        }
        completion.finish(job, new FailureAnalysisStore.Outcome("ok", summary, type, cause, reason, lines,
                hasFlaky ? output.path("is_flaky").asBoolean() : null));
        return true;
    }

    private void finishWithoutEvidence(FailureAnalysisStore.Job job, String status, String summary) {
        completion.finish(job, new FailureAnalysisStore.Outcome(status, summary, null, null, null, List.of(), null));
    }

    private String cleanText(JsonNode text, int limit) {
        return text.isTextual() ? LogCleaner.truncateCharacters(LogCleaner.redactSensitive(text.asText()), limit) : "";
    }
}
