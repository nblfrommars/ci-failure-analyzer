package com.nbl.cfa.production;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "cfa.production.enabled", havingValue = "true")
class ProductionWorker {
    private static final String IMAGE_REPO = "ghcr.io/nblfrommars/ci-sandbox";
    private static final Set<String> IN_PROGRESS = Set.of("Pending", "InProgress", "Delayed", "Cancelling");
    private static final Set<String> FAILURE = Set.of("Failed", "TimedOut", "Cancelled");
    private static final Set<String> SCRIPT_FAIL = Set.of("deploy_failed_rolled_back", "deploy_failed_rollback_failed",
            "deploy_failed_no_baseline", "deploy_failed_cleanup_failed", "image_pull_failed", "image_digest_mismatch",
            "deployment_in_progress", "invalid_rollback_image", "invalid_image_arguments");

    private final ProductionJobs jobs;
    private final ProductionTarget target;
    private final DeploymentCli cli;
    private final JsonMapper json;

    ProductionWorker(ProductionJobs jobs, ProductionTarget target, DeploymentCli cli, JsonMapper json) {
        this.jobs = jobs;
        this.target = target;
        this.cli = cli;
        this.json = json;
    }

    @Scheduled(fixedDelay = 5000)
    void run() {
        var current = jobs.active();
        if (current.isPresent()) {
            monitor(current.get());
        } else {
            jobs.claim(target.repo(), target.document()).ifPresent(this::submit);
        }
    }

    private void submit(ProductionJobs.Job job) {
        if (!job.expiresAt().isAfter(OffsetDateTime.now())) {
            jobs.finish(job, "failed", "production_approval_expired");
            return;
        }
        if (!target.matches(job.binding()) || !job.image().matches("ghcr\\.io/nblfrommars/ci-sandbox:sha-[0-9a-f]{40}")) {
            jobs.finish(job, "failed", "production_binding_invalid");
            return;
        }
        UUID command;
        try {
            String result = aws("send-command", "--document-name", target.document(), "--document-version",
                    target.documentVersion(), "--instance-ids", target.instanceId(), "--timeout-seconds", "60",
                    "--comment", "CFA audit " + job.runId(), "--parameters",
                    "CommitSha=" + commit(job) + ",ImageDigest=" + digest(job), "--query", "Command.CommandId");
            String id = json.readTree(result).asText();
            command = UUID.fromString(id);
            if (!command.toString().equals(id)) {
                throw new IllegalArgumentException("Invalid SSM command id");
            }
        } catch (RuntimeException e) {
            jobs.finish(job, "uncertain", "ssm_send_unconfirmed");
            return;
        }
        jobs.submitted(job, command);
    }

    private void monitor(ProductionJobs.Job job) {
        OffsetDateTime now = OffsetDateTime.now();
        if ("sending".equals(job.status())) {
            if (job.updatedAt().plusMinutes(1).isBefore(now)) {
                jobs.finish(job, "uncertain", "ssm_send_unconfirmed");
            }
            return;
        }
        if (!target.matches(job.binding()) || job.commandId() == null) {
            jobs.finish(job, "uncertain", "ssm_target_unverified");
            return;
        }

        JsonNode response;
        try {
            response = json.readTree(aws("get-command-invocation", "--command-id", job.commandId().toString(),
                    "--instance-id", target.instanceId(), "--plugin-name", "promoteCiSandbox"));
        } catch (RuntimeException e) {
            timeout(job, now);
            return;
        }
        String status = response.path("Status").asText();
        if (!job.commandId().toString().equals(response.path("CommandId").asText())
                || !target.instanceId().equals(response.path("InstanceId").asText())
                || !target.document().equals(response.path("DocumentName").asText())
                || !target.documentVersion().equals(response.path("DocumentVersion").asText())) {
            jobs.finish(job, "uncertain", "ssm_result_target_unverified");
        } else if ("Success".equals(status)) {
            var output = response.path("StandardOutputContent").asText().lines().toList();
            if (response.path("ResponseCode").asInt(-1) == 0 && output.containsAll(List.of(
                    "status=deployed", "commit=" + commit(job), "image=" + IMAGE_REPO + "@" + digest(job)))) {
                jobs.finish(job, "deployed", "healthy");
            } else {
                jobs.finish(job, "uncertain", "ssm_success_unverified");
            }
        } else if (FAILURE.contains(status)) {
            String reason = response.path("StandardErrorContent").asText().lines()
                    .filter(line -> line.startsWith("status=")).map(line -> line.substring(7))
                    .filter(SCRIPT_FAIL::contains).reduce((first, last) -> last).orElse("ssm_execution_failed");
            Set<String> confirmed = Set.of("deploy_failed_rolled_back", "deploy_failed_no_baseline", "image_pull_failed",
                    "image_digest_mismatch", "invalid_image_arguments");
            jobs.finish(job, confirmed.contains(reason) ? "failed" : "uncertain", reason);
        } else if (IN_PROGRESS.contains(status)) {
            timeout(job, now);
        } else {
            jobs.finish(job, "uncertain", "ssm_status_unverified");
        }
    }

    private void timeout(ProductionJobs.Job job, OffsetDateTime now) {
        if (job.updatedAt().plusMinutes(8).isBefore(now)) {
            jobs.finish(job, "uncertain", "ssm_result_unconfirmed");
        }
    }

    private String aws(String... arguments) {
        var command = new ArrayList<>(List.of(target.awsExecutable(), "ssm"));
        command.addAll(List.of(arguments));
        command.addAll(List.of("--profile", target.awsProfile(), "--region", target.region(), "--output", "json",
                "--no-cli-pager", "--no-cli-auto-prompt", "--cli-connect-timeout", "5", "--cli-read-timeout", "10"));
        return cli.run(command, 25);
    }

    private String commit(ProductionJobs.Job job) {
        return job.image().substring(job.image().lastIndexOf(":sha-") + 5);
    }

    private String digest(ProductionJobs.Job job) {
        return job.binding().path("digest").asText();
    }
}
