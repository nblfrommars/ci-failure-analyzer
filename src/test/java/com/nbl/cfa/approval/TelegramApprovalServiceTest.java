package com.nbl.cfa.approval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import com.nbl.cfa.orchestrator.OrchestratorCoordinator;
import com.nbl.cfa.orchestrator.OrchestratorContext;
import com.nbl.cfa.orchestrator.OrchestratorEvent;
import com.nbl.cfa.orchestrator.OrchestratorRun;
import com.nbl.cfa.orchestrator.OrchestratorState;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class TelegramApprovalServiceTest {

    private static final UUID ID = UUID.fromString("9c2ca555-9dbc-460f-8a54-4297b3c62eb0");
    private static final String REPO = "nblfrommars/ci-sandbox";
    private static final String IMAGE = "ghcr.io/" + REPO + ":sha-" + "a".repeat(40);
    private static final String TASK = "run-123-2";
    private static final long CHAT = -42L;
    private static final long REVIEWER = 99L;
    private final TelegramApprovalStore store = mock(TelegramApprovalStore.class);
    private final TelegramClient telegram = mock(TelegramClient.class);
    private final OrchestratorCoordinator coordinator = mock(OrchestratorCoordinator.class);
    private final TelegramApprovalService service = new TelegramApprovalService(store, telegram, coordinator,
            JsonMapper.builder().build(), REPO, CHAT, REVIEWER, 30);
    private final TelegramApprovalStore.Request request = new TelegramApprovalStore.Request(
            ID, 7L, IMAGE, OffsetDateTime.parse("2026-11-30T01:00:00Z"), TASK, REPO);

    @Test
    void sendsTheImageFromTheStoredRequest() {
        when(store.reserveNotification(REPO, CHAT, REVIEWER)).thenReturn(Optional.of(request));

        service.sendPendingRequest();

        verify(store).enqueue(REPO, CHAT, REVIEWER, 30);
        verify(telegram).sendApproval(eq(CHAT), contains(IMAGE), eq(ID));
        verify(store).markNotified(ID);
    }

    @Test
    void approvesOnceAndAuditsTheExactImage() {
        when(store.decide(ID, REPO, CHAT, REVIEWER, "APPROVED"))
                .thenReturn(Optional.of(request), Optional.empty());

        assertEquals("Đã ghi nhận duyệt image.", service.handle(update(CHAT, REVIEWER, "approve")));
        assertTrue(service.handle(update(CHAT, REVIEWER, "approve")).contains("đã xử lý"));

        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(coordinator).transition(eq(context()), eq(OrchestratorEvent.PROMOTION_APPROVED),
                isNull(), eq("approved"), payload.capture());
        assertEquals(IMAGE, payload.getValue().path("image").asText());
        assertEquals(REVIEWER, payload.getValue().path("reviewer_id").asLong());
    }

    @Test
    void rejectsAndExpiresWithoutApproval() {
        when(store.decide(ID, REPO, CHAT, REVIEWER, "REJECTED")).thenReturn(Optional.of(request));
        when(store.expire(REPO)).thenReturn(List.of(request));

        assertEquals("Đã ghi nhận từ chối.", service.handle(update(CHAT, REVIEWER, "reject")));
        service.expirePending();

        verify(coordinator).transition(eq(context()), eq(OrchestratorEvent.PROMOTION_REJECTED),
                isNull(), eq("rejected"), any());
        verify(coordinator).transition(eq(context()), eq(OrchestratorEvent.PROMOTION_EXPIRED),
                isNull(), eq("expired"), any());
    }

    @Test
    void deniesWrongChatReviewerAndMalformedDecision() {
        assertTrue(service.handle(update(CHAT, 98L, "approve")).contains("không có quyền"));
        assertTrue(service.handle(update(-41L, REVIEWER, "approve")).contains("không có quyền"));
        assertTrue(service.handle(update(CHAT, REVIEWER, "invalid")).contains("không hợp lệ"));
        assertTrue(service.handle(new TelegramClient.Update(1L, "callback", CHAT, REVIEWER, "approve:x"))
                .contains("không hợp lệ"));
        verifyNoInteractions(store, coordinator);
    }

    private TelegramClient.Update update(long chatId, long reviewerId, String action) {
        return new TelegramClient.Update(1L, "callback", chatId, reviewerId, action + ":" + ID);
    }

    private OrchestratorContext context() {
        return new OrchestratorContext(7L, new OrchestratorRun(TASK, OrchestratorState.PROMOTE_PENDING));
    }
}
