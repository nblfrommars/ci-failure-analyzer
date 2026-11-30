package com.nbl.cfa.orchestrator;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@Service
public class OrchestratorPipeline {

    private static final Set<String> TRIAGE_VERDICTS = Set.of("APP_BUG", "STALE_TEST", "needs_human");

    private final OrchestratorCoordinator coordinator;

    public OrchestratorPipeline(OrchestratorCoordinator coordinator) {
        this.coordinator = coordinator;
    }

    public OrchestratorContext run(OrchestratorContext context,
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
        if ("ok".equals(status) && output.path("passed").asBoolean() && failures.isEmpty()) {
            ObjectNode tested = ((ObjectNode) reply).deepCopy();
            tested.remove("tested_image");
            if (testedImage != null) {
                tested.put("tested_image", testedImage);
            }
            return coordinator.transition(context, OrchestratorEvent.TEST_PASSED, "test", "ok", tested);
        }
        if (!"failed".equals(status) || output.path("passed").asBoolean() || !hasTestFailures(failures)) {
            return coordinator.transition(context, OrchestratorEvent.TEST_NEEDS_HUMAN, "test", "invalid_reply", null);
        }

        context = coordinator.transition(context, OrchestratorEvent.TEST_FAILED, "test", "failed", reply);
        Map<String, Object> triageInput = new HashMap<>(triageTask.input());
        triageInput.put("failures", failures);
        if (hasText(output.path("test_path"))) {
            triageInput.put("test_path", output.path("test_path").asText());
        }
        AgentTask triageWithEvidence = new AgentTask(triageTask.taskId(), triageTask.task(), triageInput);
        return triage(context, triageWithEvidence, rollbackTask, healTask);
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

    private OrchestratorContext triage(OrchestratorContext context, AgentTask task,
                                      AgentTask rollbackTask, AgentTask healTask) {
        AgentInvocationResult result;
        try {
            result = coordinator.runAgent(task);
        } catch (IllegalStateException e) {
            return coordinator.transition(context, OrchestratorEvent.TRIAGE_NEEDS_HUMAN, "triage", "cli_error", null);
        }
        String error = invocationError(result);
        if (error != null) {
            return coordinator.transition(context, OrchestratorEvent.TRIAGE_NEEDS_HUMAN, "triage", error, null);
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
            return coordinator.transition(context, OrchestratorEvent.TRIAGE_NEEDS_HUMAN,
                    "triage", "invalid_reply", null);
        }
        return coordinator.routeTriage(context, verdict, rollbackTask, healTask).context();
    }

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
