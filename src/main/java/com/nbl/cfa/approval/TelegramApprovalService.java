package com.nbl.cfa.approval;

import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.nbl.cfa.production.ProductionTarget;
import com.nbl.cfa.orchestrator.OrchestratorContext;
import com.nbl.cfa.orchestrator.OrchestratorCoordinator;
import com.nbl.cfa.orchestrator.OrchestratorEvent;
import com.nbl.cfa.orchestrator.OrchestratorRun;
import com.nbl.cfa.orchestrator.OrchestratorState;

@Service
@ConditionalOnProperty(name = "cfa.telegram.enabled", havingValue = "true")
public class TelegramApprovalService {

    private final TelegramApprovalStore store;
    private final TelegramClient telegram;
    private final OrchestratorCoordinator coordinator;
    private final JsonMapper jsonMapper;
    private final String repo;
    private final long chatId;
    private final long reviewerId;
    private final long timeoutMinutes;

    public TelegramApprovalService(TelegramApprovalStore store, TelegramClient telegram,
                                   OrchestratorCoordinator coordinator, JsonMapper jsonMapper,
                                   @Value("${cfa.orchestrator.demo-repo}") String repo,
                                   @Value("${cfa.telegram.chat-id:0}") long chatId,
                                   @Value("${cfa.telegram.reviewer-id:0}") long reviewerId,
                                   @Value("${cfa.telegram.approval-timeout-minutes:30}") long timeoutMinutes) {
        if (chatId == 0 || reviewerId <= 0) {
            throw new IllegalArgumentException("Đặt TELEGRAM_CHAT_ID và TELEGRAM_REVIEWER_ID khi bật Telegram approval");
        }
        if (timeoutMinutes < 1 || timeoutMinutes > 1440) {
            throw new IllegalArgumentException("Telegram approval timeout phải trong khoảng 1..1440 phút");
        }
        this.store = store;
        this.telegram = telegram;
        this.coordinator = coordinator;
        this.jsonMapper = jsonMapper;
        this.repo = repo;
        this.chatId = chatId;
        this.reviewerId = reviewerId;
        this.timeoutMinutes = timeoutMinutes;
    }

    void sendPendingRequest() {
        store.enqueue(repo, chatId, reviewerId, timeoutMinutes);
        store.reserveNotification(repo, chatId, reviewerId).ifPresent(request -> {
            var target = productionBinding(request);
            String prompt = target == null ? "Ghi nhận duyệt kết quả staging?"
                    : approvalQuestion(target)
                    + "\nĐích: " + target.path("region").asText() + " / " + target.path("instance_id").asText()
                    + "\nSSM: " + target.path("document").asText() + " v" + target.path("document_version").asText()
                    + "\nDigest: " + target.path("digest").asText();
            telegram.sendApproval(chatId, prompt
                    + "\nRepo: " + request.repo() + "\nRun: " + request.taskId()
                    + "\nImage: " + request.image() + "\nHết hạn: " + request.expiresAt().toInstant(), request.id());
            store.markNotified(request.id());
        });
    }

    @Transactional
    public void expirePending() {
        store.expire(repo).forEach(request -> audit(request, Decision.EXPIRED, null));
    }

    @Transactional
    public String handle(TelegramClient.Update update) {
        if (update.chatId() != chatId || update.reviewerId() != reviewerId) {
            return "Em không có quyền duyệt yêu cầu này.";
        }
        String[] fields = update.data().split(":", 2);
        if (fields.length != 2 || fields[1].length() != 36) {
            return "Yêu cầu không hợp lệ.";
        }
        Decision decision = switch (fields[0]) {
            case "approve" -> Decision.APPROVED;
            case "reject" -> Decision.REJECTED;
            default -> null;
        };
        if (decision == null) {
            return "Yêu cầu không hợp lệ.";
        }
        UUID id;
        try {
            id = UUID.fromString(fields[1]);
        } catch (IllegalArgumentException e) {
            return "Yêu cầu không hợp lệ.";
        }
        return store.decide(id, repo, chatId, reviewerId, decision.name()).map(request -> {
            audit(request, decision, reviewerId);
            return decision == Decision.APPROVED ? "Đã ghi nhận duyệt image." : "Đã ghi nhận từ chối.";
        }).orElse("Yêu cầu đã hết hạn, đã xử lý hoặc không tồn tại.");
    }

    private void audit(TelegramApprovalStore.Request request, Decision decision, Long actor) {
        ObjectNode payload = jsonMapper.createObjectNode()
                .put("approval_id", request.id().toString())
                .put("repo", request.repo())
                .put("image", request.image());
        if (actor != null) {
            payload.put("reviewer_id", actor.longValue());
        }
        var target = productionBinding(request);
        if (target != null) {
            payload.set("production_binding", target);
        }
        var context = new OrchestratorContext(request.runId(),
                new OrchestratorRun(request.taskId(), OrchestratorState.PROMOTE_PENDING));
        coordinator.transition(context, decision.event, null, decision.name().toLowerCase(java.util.Locale.ROOT), payload);
    }

    private JsonNode productionBinding(TelegramApprovalStore.Request request) {
        return request.productionBinding() == null ? null : jsonMapper.readTree(request.productionBinding());
    }

    private String approvalQuestion(JsonNode target) {
        return ProductionTarget.ROLLBACK_DOCUMENT.equals(target.path("document").asText())
                ? "Duyệt ca kiểm chứng rollback trên đích thử EC2?"
                : "Duyệt triển khai production lên EC2?";
    }

    private enum Decision {
        APPROVED(OrchestratorEvent.PROMOTION_APPROVED),
        REJECTED(OrchestratorEvent.PROMOTION_REJECTED),
        EXPIRED(OrchestratorEvent.PROMOTION_EXPIRED);

        private final OrchestratorEvent event;

        Decision(OrchestratorEvent event) {
            this.event = event;
        }
    }
}
