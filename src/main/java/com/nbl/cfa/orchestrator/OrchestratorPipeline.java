package com.nbl.cfa.orchestrator;

import com.nbl.cfa.worker.LogCleaner;
import com.nbl.cfa.production.ProductionTarget;
import com.nbl.cfa.production.StagingImageEvidence;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@Service
public class OrchestratorPipeline {

    private static final Set<String> TRIAGE_VERDICTS = Set.of("APP_BUG", "STALE_TEST", "needs_human");
    private static final int MAX_HEAL_ROUNDS = 3;

    private final OrchestratorCoordinator coordinator;
    private final StaleTestSupport staleTests;
    private final FixEligibility fix;
    private final ProductionTarget production;
    private final StagingImageEvidence stagingImages;

    public OrchestratorPipeline(OrchestratorCoordinator coordinator, StaleTestSupport staleTests, FixEligibility fix) {
        this(coordinator, staleTests, fix, null, null);
    }

    @Autowired
    public OrchestratorPipeline(OrchestratorCoordinator coordinator, StaleTestSupport staleTests, FixEligibility fix,
                                ProductionTarget production, StagingImageEvidence stagingImages) {
        this.coordinator = coordinator;
        this.staleTests = staleTests;
        this.fix = fix;
        this.production = production;
        this.stagingImages = stagingImages;
    }

    public synchronized OrchestratorContext run(OrchestratorContext context,
                                   AgentTask deployTask,
                                   AgentTask testTask,
                                   AgentTask triageTask,
                                   AgentTask rollbackTask,
                                   AgentTask healTask) {
        Objects.requireNonNull(context, "context không được null");
        context = coordinator.transition(context, OrchestratorEvent.START_DEPLOY,
                null, "accepted", null);
        OrchestratorCoordinator.AgentStepResult deployStep = coordinator.executeAgentWithContext(
                context, deployTask, OrchestratorEvent.DEPLOY_SUCCEEDED, OrchestratorEvent.DEPLOY_FAILED);
        context = deployStep.context();
        if (context.run().state() != OrchestratorState.TESTING) {
            return context;
        }
        String testedImage = verifiedImage(deployTask, deployStep.result().payload());
        Object headSha = testTask.input() == null ? null : testTask.input().get("head_sha");
        if (headSha != null && (testedImage == null || !testedImage.endsWith(":sha-" + headSha))) {
            return coordinator.transition(context, OrchestratorEvent.TEST_NEEDS_HUMAN,
                    "test", "staging_sha_unverified", null);
        }
        Object expectedUrl = deployTask.input() == null ? null : deployTask.input().get("staging_url");
        if (expectedUrl != null) {
            JsonNode deployment = deployStep.result().payload().path("output");
            if (!expectedUrl.equals(deployment.path("url").asText(""))) {
                return coordinator.transition(context, OrchestratorEvent.TEST_NEEDS_HUMAN,
                        "test", "staging_url_unverified", null);
            }
            Map<String, Object> input = new HashMap<>(testTask.input());
            input.put("staging_url", deployment.path("url").asText());
            input.put("staging_health", deployment.path("health").asText());
            testTask = new AgentTask(testTask.taskId(), testTask.task(), input);
        }

        Object repo = deployTask.input() == null ? null : deployTask.input().get("repo_full_name");
        boolean productionEnabled = production != null && production.enabledFor(repo);
        var beforeTest = productionEnabled ? stagingImages.inspect(testedImage)
                : Optional.<StagingImageEvidence.Snapshot>empty();
        AgentInvocationResult test;
        try {
            test = coordinator.runAgent(testTask);
        } catch (IllegalStateException e) {
            return coordinator.transition(context, OrchestratorEvent.TEST_NEEDS_HUMAN, "test", "cli_error", null);
        }
        String testError = invocationError(test);
        if (testError != null) {
            return coordinator.transition(context, OrchestratorEvent.TEST_NEEDS_HUMAN, "test", testError, null);
        }
        JsonNode reply = test.payload();
        JsonNode output = reply.path("output");
        JsonNode failures = output.path("failures");
        String status = reply.path("status").asText("");
        if (!validEnvelope(reply, testTask) || !output.path("passed").isBoolean() || !failures.isArray()) {
            return coordinator.transition(context, OrchestratorEvent.TEST_NEEDS_HUMAN, "test", "invalid_reply", null);
        }
        if (expectedUrl != null && !expectedUrl.equals(output.path("staging_url").asText(""))) {
            return coordinator.transition(context, OrchestratorEvent.TEST_NEEDS_HUMAN,
                    "test", "test_staging_url_unverified", null);
        }
        if ("ok".equals(status) && output.path("passed").asBoolean() && failures.isEmpty()) {
            if (!TestInventory.isSpecPath(output.path("test_path").asText(""))) {
                return coordinator.transition(context, OrchestratorEvent.TEST_NEEDS_HUMAN,
                        "test", "test_spec_path_invalid", null);
            }
            ObjectNode tested = ((ObjectNode) reply).deepCopy();
            tested.remove("tested_image");
            tested.remove("production_binding");
            if (testedImage != null) {
                tested.put("tested_image", testedImage);
            }
            var verified = beforeTest.filter(snapshot -> stagingImages.inspect(testedImage).filter(snapshot::equals).isPresent());
            if (verified.isPresent()) {
                var binding = tested.putObject("production_binding");
                production.bind(binding, verified.get().digest());
                return coordinator.productionTestPassed(context, tested, binding);
            }
            return coordinator.transition(context, OrchestratorEvent.TEST_PASSED, "test", "ok", tested);
        }
        if (!"failed".equals(status) || output.path("passed").asBoolean() || !hasTestFailures(failures)) {
            return coordinator.transition(context, OrchestratorEvent.TEST_NEEDS_HUMAN, "test", "invalid_reply", null);
        }

        ObjectNode evidence = failureEvidence((ObjectNode) reply, output, failures);
        context = coordinator.transition(context, OrchestratorEvent.TEST_FAILED, "test", "failed", evidence);
        var rollbackInput = new HashMap<>(rollbackTask.input());
        if (testedImage != null) {
            String previous = deployStep.result().payload().path("output").path("previous_image").asText("");
            rollbackInput.put("expected_current_image", testedImage);
            rollbackInput.put("expected_previous_image", previous);
        }
        rollbackTask = new AgentTask(rollbackTask.taskId(), rollbackTask.task(), rollbackInput);
        return triageAndHeal(context, triageTask, rollbackTask, healTask, evidence, headSha, testedImage, expectedUrl);
    }

    private AgentTask triageTask(AgentTask template, ObjectNode evidence, Object headSha, int round) {
        Map<String, Object> triageInput = new HashMap<>(template.input());
        if (headSha != null) {
            triageInput.put("head_sha", headSha);
        }
        evidence.path("output").properties().forEach(entry -> {
            if (!entry.getKey().equals("passed")) {
                JsonNode value = entry.getValue();
                triageInput.put(entry.getKey(), value.isTextual() ? value.asText() : value);
            }
        });
        if (round > 0) {
            triageInput.put("heal_round", round);
        }
        return new AgentTask(template.taskId() + (round == 0 ? "" : "-" + round), template.task(), triageInput);
    }

    private ObjectNode failureEvidence(ObjectNode reply, JsonNode output, JsonNode failures) {
        ObjectNode envelope = reply.objectNode();
        envelope.put("task_id", reply.path("task_id").asText());
        envelope.put("status", "failed");
        envelope.put("summary", "Playwright test failed");
        ObjectNode evidence = envelope.putObject("output");
        evidence.put("passed", false);
        var sanitized = evidence.putArray("failures");
        for (int index = 0; index < Math.min(8, failures.size()); index++) {
            JsonNode failure = failures.get(index);
            sanitized.addObject()
                    .put("title", cleanEvidence(failure.path("title").asText(), 160))
                    .put("error", cleanEvidence(failure.path("error").asText(), 800));
        }
        String path = output.path("test_path").asText("");
        if (TestChangeContext.safePath(path) && !path.startsWith("/") && !path.contains("..")) {
            evidence.put("test_path", path);
        }
        if (hasText(output.path("output_tail"))) {
            evidence.put("output_tail", cleanEvidence(output.path("output_tail").asText(), 800));
        }
        String artifact = output.path("artifact_ref").asText("");
        if (artifact.matches("ci-failure-testgen-[a-z0-9_]{8}")) {
            evidence.put("artifact_ref", artifact);
        }
        return envelope;
    }

    private String cleanEvidence(String text, int limit) {
        return LogCleaner.truncateTail(LogCleaner.redactSensitive(text), limit);
    }

    private String verifiedImage(AgentTask task, JsonNode payload) {
        JsonNode deployment = payload.path("output");
        String image = deployment.path("image").asText("");
        if (image.matches("ghcr\\.io/[a-z0-9._-]+/[a-z0-9._/-]+:sha-[a-f0-9]{40}")
                && task.input() != null && image.equals(task.input().get("tag"))
                && "healthy".equals(deployment.path("health").asText())) {
            return image;
        }
        return null;
    }

    private OrchestratorContext triageAndHeal(OrchestratorContext context, AgentTask triageTemplate,
                                             AgentTask rollbackTask, AgentTask healTemplate, ObjectNode evidence,
                                             Object headSha, String image, Object stagingUrl) {
        StaleTestSupport.Spec spec = null;
        String candidate = null;
        for (int round = 0; ; round++) {
            TriageResult triage = classify(triageTask(triageTemplate, evidence, headSha, round));
            if (triage.error() != null) {
                return coordinator.transition(context, OrchestratorEvent.TRIAGE_NEEDS_HUMAN,
                        "triage", triage.error(), null);
            }
            JsonNode verdict = triage.verdict();
            if (!"STALE_TEST".equals(verdict.path("verdict").asText())) {
                if ("APP_BUG".equals(verdict.path("verdict").asText())) {
                    var audit = ((ObjectNode) verdict).deepCopy();
                    String repo = Objects.toString(triageTemplate.input().get("repo_full_name"), null);
                    var decision = fix.appBug(repo, context.auditRunId(), evidence);
                    var eligibility = audit.putObject("fix_eligibility")
                            .put("eligible", decision.eligible()).put("reason", decision.reason());
                    if (decision.eligible()) {
                        eligibility.put("file", decision.file()).put("branch", decision.branch());
                    }
                    verdict = audit;
                }
                return coordinator.routeTriage(context, verdict, rollbackTask, healTemplate).context();
            }
            ObjectNode audit = evidence.objectNode().put("heal_round", Math.min(round + 1, MAX_HEAL_ROUNDS))
                    .put("max_heal_rounds", MAX_HEAL_ROUNDS);
            audit.set("triage", verdict);
            if (round == MAX_HEAL_ROUNDS) {
                return coordinator.transition(context, OrchestratorEvent.HEAL_LIMIT_REACHED,
                        "triage", "heal_limit_reached", audit);
            }
            context = coordinator.transition(context, OrchestratorEvent.TRIAGE_STALE_TEST, "triage", "ok", audit);
            JsonNode checked;
            String status;
            String sha;
            try {
                if (!(headSha instanceof String head) || !(stagingUrl instanceof String url) || image == null) {
                    throw new IOException("missing_verified_staging");
                }
                sha = head;
                if (spec == null) {
                    spec = staleTests.load(healTemplate.input(), evidence.path("output").path("test_path").asText(""));
                    candidate = spec.content();
                }
                candidate = proposeSelector(healTemplate, evidence, verdict, spec.path(), candidate, sha, url, round + 1);
                checked = staleTests.validate(spec, candidate, image, url);
                status = checked.path("status").asText("");
                if (!image.equals(checked.path("tested_image").asText())
                        || !url.equals(checked.path("staging_url").asText())
                        || !Set.of("passed", "failed").contains(status)) {
                    throw new IOException("heal_validation_inconclusive");
                }
            } catch (IOException | RuntimeException e) {
                return coordinator.transition(context, OrchestratorEvent.HEAL_FAILED, "test", "heal_unavailable", audit);
            }
            audit.put("test_path", spec.path()).put("tested_image", image);
            context = coordinator.transition(context, OrchestratorEvent.HEAL_SUCCEEDED, "test", "validated", audit);
            if ("passed".equals(status)) {
                context = coordinator.transition(context, OrchestratorEvent.HEALED_TEST_PASSED, "test", "ok", audit);
                return publishHealed(context, spec, candidate, sha, audit);
            }
            evidence = validationEvidence(evidence, checked, spec.path(), round + 1);
            context = coordinator.transition(context, OrchestratorEvent.TEST_FAILED, "test", "failed", evidence);
        }
    }

    private String proposeSelector(AgentTask template, ObjectNode failure, JsonNode verdict, String testPath,
                                   String source, String sha, String url, int round) throws IOException {
        var selectors = staleTests.selectors(source);
        if (selectors.isEmpty()) {
            throw new IOException("no_supported_locators");
        }
        Map<String, Object> input = Map.of("action", "propose_selector_heal", "head_sha", sha, "staging_url", url,
                "test_path", testPath, "heal_round", round, "max_heal_rounds", MAX_HEAL_ROUNDS,
                "selectors", selectors, "failure", failure.path("output"), "triage", verdict);
        AgentTask task = new AgentTask(template.taskId() + "-" + round, "test", input);
        AgentInvocationResult result = coordinator.runAgent(task);
        JsonNode reply = result.payload();
        if (invocationError(result) != null || !validEnvelope(reply, task) || !"ok".equals(reply.path("status").asText())) {
            throw new IOException("invalid_heal_reply");
        }
        JsonNode output = reply.path("output");
        String oldLocator = output.path("old_locator").asText("");
        if (!selectors.contains(oldLocator)) {
            throw new IOException("unknown_locator");
        }
        return staleTests.apply(source, oldLocator, output.path("new_locator").asText(""));
    }

    private ObjectNode validationEvidence(ObjectNode previous, JsonNode checked, String testPath, int round) {
        ObjectNode envelope = previous.deepCopy();
        ObjectNode output = envelope.putObject("output");
        output.put("passed", false).put("test_path", testPath);
        String tail = checked.path("output").asText("");
        String checkedPath = checked.path("test_path").asText("");
        String file = checkedPath.substring(checkedPath.lastIndexOf('/') + 1);
        if (!file.isEmpty()) {
            tail = tail.replace(file, testPath.substring(testPath.lastIndexOf('/') + 1));
        }
        String cleaned = cleanEvidence(tail, 800);
        output.put("output_tail", cleaned);
        var failures = output.putArray("failures");
        JsonNode titles = checked.path("failed_titles");
        JsonNode messages = checked.path("failure_messages");
        for (int index = 0; index < Math.min(8, titles.size()); index++) {
            String error = messages.path(index).asText("");
            failures.addObject().put("title", cleanEvidence(titles.path(index).asText(), 160))
                    .put("error", error.isBlank() ? cleaned : cleanEvidence(error, 800));
        }
        if (failures.isEmpty()) {
            failures.addObject().put("title", testPath).put("error", cleaned);
        }
        String artifact = checked.path("artifact_ref").asText("");
        if (artifact.matches("ci-failure-testgen-[a-z0-9_]{8}")) {
            output.put("artifact_ref", artifact);
        }
        envelope.put("heal_round", round);
        return envelope;
    }

    private OrchestratorContext publishHealed(OrchestratorContext context, StaleTestSupport.Spec spec,
                                              String candidate, String sha, ObjectNode audit) {
        try {
            var pr = staleTests.publish(spec, candidate, sha);
            if (pr.url() == null || !pr.url().startsWith("https://github.com/" + spec.repo().repoFullName() + "/pull/")) {
                throw new IllegalStateException("Unexpected pull request URL");
            }
            audit.put("pr_url", pr.url()).put("branch", pr.branch());
        } catch (RuntimeException e) {
            return coordinator.transition(context, OrchestratorEvent.TEST_PR_FAILED, null, "publish_failed", audit);
        }
        return coordinator.transition(context, OrchestratorEvent.TEST_PR_OPENED, null, "ok", audit);
    }

    private TriageResult classify(AgentTask task) {
        AgentInvocationResult result;
        try {
            result = coordinator.runAgent(task);
        } catch (IllegalStateException e) {
            return new TriageResult(null, "cli_error");
        }
        String error = invocationError(result);
        if (error != null) {
            return new TriageResult(null, error);
        }
        JsonNode reply = result.payload();
        // The existing Triage playbook also supports a standalone verdict object.
        JsonNode verdict = reply.has("output") ? reply.path("output") : reply;
        String status = reply.path("status").asText("");
        if ((reply.has("output") ? !"ok".equals(status) || !validEnvelope(reply, task)
                                 : !status.isEmpty() && !"ok".equals(status))
                || !TRIAGE_VERDICTS.contains(verdict.path("verdict").asText(""))
                || !hasText(verdict.path("reason")) || !verdict.path("evidence").isArray()
                || (!"needs_human".equals(verdict.path("verdict").asText()) && verdict.path("evidence").isEmpty())) {
            return new TriageResult(null, "invalid_reply");
        }
        return new TriageResult(verdict, null);
    }

    private record TriageResult(JsonNode verdict, String error) {}

    private String invocationError(AgentInvocationResult result) {
        if (result.timedOut()) {
            return "timeout";
        }
        if (result.exitCode() != 0) {
            return "cli_exit_" + result.exitCode();
        }
        if (result.payload() == null || !result.payload().isObject()) {
            return "invalid_reply";
        }
        String status = result.payload().path("status").asText("");
        return switch (status) {
            case "needs_human" -> "needs_human";
            case "ok", "failed", "" -> null;
            default -> "invalid_reply";
        };
    }

    private boolean validEnvelope(JsonNode reply, AgentTask task) {
        return task.taskId().equals(reply.path("task_id").asText(""))
                && reply.path("output").isObject() && hasText(reply.path("summary"));
    }

    private boolean hasTestFailures(JsonNode failures) {
        if (failures.isEmpty()) {
            return false;
        }
        for (JsonNode failure : failures) {
            if (!hasText(failure.path("title")) || !hasText(failure.path("error"))) {
                return false;
            }
        }
        return true;
    }

    private boolean hasText(JsonNode node) {
        return node.isTextual() && !node.asText().isBlank();
    }
}
