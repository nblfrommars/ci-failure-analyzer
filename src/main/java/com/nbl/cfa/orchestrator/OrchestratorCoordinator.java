package com.nbl.cfa.orchestrator;

import com.nbl.cfa.worker.LogCleaner;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Điều phối task qua OpenClaw và ghi lại mọi transition vào audit store. */
@Service
public class OrchestratorCoordinator {
    private static final Pattern SHA_IMAGE = Pattern.compile("(ghcr\\.io/[a-z0-9._-]+/[a-z0-9._/-]+):sha-[0-9a-f]{40}");

    private final OpenClawAgentClient agentClient;
    private final OrchestratorStateMachine stateMachine;
    private final OrchestratorAuditStore auditStore;
    private final JsonMapper jsonMapper;

    public OrchestratorCoordinator(OpenClawAgentClient agentClient,
                                   OrchestratorStateMachine stateMachine,
                                   OrchestratorAuditStore auditStore,
                                   JsonMapper jsonMapper) {
        this.agentClient = agentClient;
        this.stateMachine = stateMachine;
        this.auditStore = auditStore;
        this.jsonMapper = jsonMapper;
    }

    public Optional<OrchestratorContext> startIfAbsent(AgentTask task, String repoFullName,
                                     Long githubRunId, Integer runAttempt,
                                     String llmProfile, String llmModel) {
        Objects.requireNonNull(task, "task không được null");
        if (repoFullName == null || repoFullName.isBlank()) {
            throw new IllegalArgumentException("repoFullName không được rỗng");
        }
        OrchestratorRun run = stateMachine.initial(task.taskId());
        return auditStore.createRunIfAbsent(task.taskId(), repoFullName,
                githubRunId, runAttempt, run.state(), llmProfile, llmModel)
                .map(auditRunId -> new OrchestratorContext(auditRunId, run));
    }

    public OrchestratorContext transition(OrchestratorContext context,
                                          OrchestratorEvent event,
                                          String agentId, String status,
                                          JsonNode payload) {
        Objects.requireNonNull(context, "context không được null");
        OrchestratorRun before = context.run();
        OrchestratorRun after = stateMachine.transition(before, event);
        auditStore.recordTransition(context.auditRunId(), before.state(), event,
                after.state(), agentId, status, toJson(payload));
        return new OrchestratorContext(context.auditRunId(), after);
    }

    public AgentInvocationResult executeAgent(OrchestratorContext context,
                                              AgentTask task,
                                              OrchestratorEvent successEvent,
                                              OrchestratorEvent failureEvent) {
        return executeAgentStep(context, task, successEvent, failureEvent).result();
    }

    OrchestratorContext productionTestPassed(OrchestratorContext context, JsonNode payload, JsonNode binding) {
        var next = stateMachine.transition(context.run(), OrchestratorEvent.TEST_PASSED);
        auditStore.recordProductionTestPassed(context.auditRunId(), toJson(payload), toJson(binding));
        return new OrchestratorContext(context.auditRunId(), next);
    }

    public AgentStepResult executeAgentWithContext(OrchestratorContext context,
                                                   AgentTask task,
                                                   OrchestratorEvent successEvent,
                                                   OrchestratorEvent failureEvent) {
        AgentStep step = executeAgentStep(context, task, successEvent, failureEvent);
        return new AgentStepResult(step.context(), step.result());
    }

    public AgentInvocationResult runAgent(AgentTask task) {
        return agentClient.call(resolveAgent(task.task()), task);
    }

    /** Route Triage sang rollback/heal; agent không tự giao tiếp với nhau. */
    public BranchExecution routeTriage(OrchestratorContext context, JsonNode triagePayload,
                                       AgentTask rollbackTask, AgentTask healTask) {
        Objects.requireNonNull(context, "context không được null");
        Objects.requireNonNull(triagePayload, "triagePayload không được null");
        String verdict = triagePayload.path("verdict").asText("");
        return switch (verdict) {
            case "APP_BUG" -> {
                OrchestratorContext next = transition(context, OrchestratorEvent.TRIAGE_APP_BUG,
                        "triage", "ok", triagePayload);
                AgentStep step = rollbackStaging(next, rollbackTask);
                yield new BranchExecution("APP_BUG", step.context(), step.result());
            }
            case "STALE_TEST" -> {
                AgentTask boundedHealTask = boundHealRounds(healTask);
                OrchestratorContext next = transition(context, OrchestratorEvent.TRIAGE_STALE_TEST,
                        "triage", "ok", triagePayload);
                AgentStep step = executeAgentStep(next, boundedHealTask,
                        OrchestratorEvent.HEAL_SUCCEEDED, OrchestratorEvent.HEAL_FAILED);
                yield new BranchExecution("STALE_TEST", step.context(), step.result());
            }
            case "needs_human" -> {
                OrchestratorContext next = transition(context, OrchestratorEvent.TRIAGE_NEEDS_HUMAN,
                        "triage", "ok", triagePayload);
                yield new BranchExecution("needs_human", next, null);
            }
            default -> throw new IllegalArgumentException("Verdict Triage không hợp lệ: " + verdict);
        };
    }

    private AgentStep rollbackStaging(OrchestratorContext context, AgentTask task) {
        String current = Objects.toString(task.input().get("expected_current_image"), "");
        String previous = Objects.toString(task.input().get("expected_previous_image"), "");
        var audit = jsonMapper.createObjectNode();
        var from = SHA_IMAGE.matcher(current);
        var to = SHA_IMAGE.matcher(previous);
        if (!from.matches() || !to.matches() || current.equals(previous) || !from.group(1).equals(to.group(1))) {
            return new AgentStep(transition(context, OrchestratorEvent.ROLLBACK_FAILED,
                    "deploy", "rollback_target_unavailable", audit), null);
        }
        audit.put("failed_image", current).put("expected_image", previous);
        AgentInvocationResult result;
        try {
            result = runAgent(task);
        } catch (IllegalStateException e) {
            return new AgentStep(transition(context, OrchestratorEvent.ROLLBACK_FAILED,
                    "deploy", "cli_error", audit), null);
        }
        JsonNode reply = result.payload();
        boolean verified = !result.timedOut() && result.exitCode() == 0 && reply != null
                && task.taskId().equals(reply.path("task_id").asText())
                && "ok".equals(reply.path("status").asText())
                && previous.equals(reply.path("output").path("rolled_back_to").asText())
                && "healthy".equals(reply.path("output").path("health").asText());
        if (!verified) {
            String status = result.timedOut() ? "timeout" : "rollback_unverified";
            return new AgentStep(transition(context, OrchestratorEvent.ROLLBACK_FAILED,
                    "deploy", status, audit), result);
        }
        audit.put("rolled_back_to", previous).put("health", "healthy");
        return new AgentStep(transition(context, OrchestratorEvent.ROLLBACK_SUCCEEDED,
                "deploy", "ok", audit), result);
    }

    private AgentStep executeAgentStep(OrchestratorContext context,
                                       AgentTask task,
                                       OrchestratorEvent successEvent,
                                       OrchestratorEvent failureEvent) {
        String agentId = resolveAgent(task.task());
        boolean deploy = failureEvent == OrchestratorEvent.DEPLOY_FAILED;
        AgentInvocationResult result;
        try {
            result = agentClient.call(agentId, task);
        } catch (IllegalStateException e) {
            if (!deploy) {
                throw e;
            }
            var next = transition(context, failureEvent, agentId, "cli_error", null);
            return new AgentStep(next, null);
        }
        String status = result.payload() == null ? "" : result.payload().path("status").asText("");
        boolean success = !result.timedOut()
                && result.exitCode() == 0
                && result.payload() != null
                && ("ok".equalsIgnoreCase(status)
                || "passed".equalsIgnoreCase(status)
                || "completed".equalsIgnoreCase(status));
        JsonNode audit = !success && deploy ? deployFailure(task, result.payload()) : result.payload();
        OrchestratorContext next = transition(context, success ? successEvent : failureEvent, agentId,
                success ? "ok" : deploy && result.timedOut() ? "timeout" : "failed", audit);
        return new AgentStep(next, result);
    }

    private JsonNode deployFailure(AgentTask task, JsonNode reply) {
        var audit = jsonMapper.createObjectNode();
        if (reply == null || !task.taskId().equals(reply.path("task_id").asText())) {
            return audit;
        }
        audit.put("task_id", task.taskId());
        if (reply.path("summary").isTextual()) {
            audit.put("summary", LogCleaner.truncateCharacters(
                    LogCleaner.redactSensitive(reply.path("summary").asText()), 1000));
        }
        var evidence = audit.putObject("output");
        JsonNode output = reply.path("output");
        for (String key : java.util.List.of("log", "error")) {
            if (output.path(key).isTextual()) {
                evidence.put(key, LogCleaner.truncateTail(LogCleaner.redactSensitive(output.path(key).asText()), 3000));
            }
        }
        return audit;
    }

    private AgentTask boundHealRounds(AgentTask task) {
        Objects.requireNonNull(task, "healTask không được null");
        Map<String, Object> input = new java.util.HashMap<>(task.input() == null ? Map.of() : task.input());
        int round = 1;
        Object rawRound = input.get("heal_round");
        if (rawRound instanceof Number number) {
            round = number.intValue();
        }
        if (round < 1 || round > 3) {
            throw new IllegalStateException("Heal vượt quá giới hạn 3 vòng");
        }
        input.put("max_heal_rounds", 3);
        input.put("heal_round", round);
        return new AgentTask(task.taskId(), task.task(), Map.copyOf(input));
    }

    public record BranchExecution(String verdict, OrchestratorContext context,
                                  AgentInvocationResult actionResult) {
    }

    public record AgentStepResult(OrchestratorContext context, AgentInvocationResult result) {
    }

    private record AgentStep(OrchestratorContext context, AgentInvocationResult result) {
    }

    public String agentFor(String task) {
        return resolveAgent(task);
    }

    private String resolveAgent(String task) {
        return switch (task) {
            case "deploy" -> "deploy";
            case "test" -> "test";
            case "triage" -> "triage";
            default -> throw new IllegalArgumentException("Task không hợp lệ: " + task);
        };
    }

    private String toJson(JsonNode payload) {
        if (payload == null) {
            return "{}";
        }
        try {
            return jsonMapper.writeValueAsString(payload);
        } catch (Exception e) {
            return "{\"serialization_error\":true}";
        }
    }
}
