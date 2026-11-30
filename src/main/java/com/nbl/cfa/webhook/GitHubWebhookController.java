package com.nbl.cfa.webhook;

import com.nbl.cfa.messaging.RabbitConfig;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/webhooks")
public class GitHubWebhookController {

    private static final Logger log = LoggerFactory.getLogger(GitHubWebhookController.class);

    private final WebhookSignatureVerifier verifier;
    private final JsonMapper jsonMapper;
    private final RabbitTemplate rabbitTemplate;

    public GitHubWebhookController(WebhookSignatureVerifier verifier,
                                   JsonMapper jsonMapper,
                                   RabbitTemplate rabbitTemplate) {
        this.verifier = verifier;
        this.jsonMapper = jsonMapper;
        this.rabbitTemplate = rabbitTemplate;
    }

    @PostMapping("/github")
    public ResponseEntity<String> receive(
            @RequestHeader(value = "X-GitHub-Event", required = false) String event,
            @RequestHeader(value = "X-GitHub-Delivery", required = false) String deliveryId,
            @RequestHeader(value = "X-Hub-Signature-256", required = false) String signature,
            @RequestBody byte[] body) {

        if (!verifier.isValid(body, signature)) {
            log.warn("Webhook bị từ chối: chữ ký không hợp lệ hoặc thiếu");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("invalid signature");
        }
        if ("ping".equals(event)) {
            return ResponseEntity.ok("pong");
        }
        if ("push".equals(event)) {
            return receivePush(body);
        }
        if (!"workflow_run".equals(event)) {
            return ResponseEntity.accepted().body("ignored event");
        }

        WorkflowRunEvent payload;
        try {
            payload = jsonMapper.readValue(new String(body, StandardCharsets.UTF_8), WorkflowRunEvent.class);
        } catch (RuntimeException e) {
            log.warn("Payload workflow_run không đọc được (delivery={})", deliveryId, e);
            return ResponseEntity.badRequest().body("invalid payload");
        }

        if (!"completed".equals(payload.action())
                || payload.workflowRun() == null
                || payload.repository() == null) {
            return ResponseEntity.accepted().body("ignored action");
        }

        WorkflowRunEvent.WorkflowRun run = payload.workflowRun();
        List<WorkflowRunEvent.PullRequest> prs = run.pullRequests();
        Integer prNumber = (prs == null || prs.isEmpty()) ? null : prs.get(0).number();
        Long installationId = payload.installation() == null ? null : payload.installation().id();

        WorkflowRunMessage message = new WorkflowRunMessage(
                deliveryId,
                installationId,
                payload.repository().fullName(),
                run.id(),
                run.runAttempt(),
                run.headSha(),
                run.headBranch(),
                prNumber,
                run.status(),
                run.conclusion(),
                run.htmlUrl(),
                run.path(),
                run.event());

        rabbitTemplate.convertAndSend(RabbitConfig.WORKFLOW_RUN_QUEUE, jsonMapper.writeValueAsString(message));
        log.info("Đã đưa vào hàng đợi: repo={} run={} attempt={} conclusion={}",
                message.repoFullName(), message.runId(), message.runAttempt(), message.conclusion());

        return ResponseEntity.accepted().body("queued");
    }

    private ResponseEntity<String> receivePush(byte[] body) {
        JsonNode payload;
        try {
            payload = jsonMapper.readTree(body);
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().body("invalid push payload");
        }
        if (payload == null || !payload.isObject()) {
            return ResponseEntity.badRequest().body("invalid push payload");
        }
        String ref = payload.path("ref").asText("");
        if (!ref.startsWith("refs/heads/") || payload.path("deleted").asBoolean(false)) {
            return ResponseEntity.accepted().body("ignored ref");
        }
        String branch = ref.substring("refs/heads/".length());
        String repo = payload.path("repository").path("full_name").asText("");
        String before = payload.path("before").asText("");
        String after = payload.path("after").asText("");
        if (branch.isBlank() || branch.length() > 255 || !repo.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
                || !before.matches("[0-9a-fA-F]{40}") || !after.matches("[0-9a-fA-F]{40}")) {
            return ResponseEntity.badRequest().body("invalid push range");
        }
        long installationId = payload.path("installation").path("id").asLong();
        var push = new PushMessage(repo, installationId > 0 ? installationId : null, branch,
                before.toLowerCase(Locale.ROOT), after.toLowerCase(Locale.ROOT));
        rabbitTemplate.convertAndSend(RabbitConfig.WORKFLOW_RUN_QUEUE, jsonMapper.writeValueAsString(new PushMessage.Queued(push)));
        return ResponseEntity.accepted().body("queued");
    }
}
