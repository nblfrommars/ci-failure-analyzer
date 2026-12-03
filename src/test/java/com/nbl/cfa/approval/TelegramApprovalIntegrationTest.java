package com.nbl.cfa.approval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.UUID;
import com.nbl.cfa.analyzer.FailureAnalysisStore;
import com.nbl.cfa.orchestrator.OpenClawAgentClient;
import com.nbl.cfa.orchestrator.OrchestratorAuditStore;
import com.nbl.cfa.orchestrator.OrchestratorCoordinator;
import com.nbl.cfa.orchestrator.OrchestratorStateMachine;
import com.nbl.cfa.orchestrator.OrchestratorState;
import com.nbl.cfa.orchestrator.OrchestratorEvent;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
class TelegramApprovalIntegrationTest {

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("pgvector/pgvector:pg16"));

    @Test
    void persistsApprovalRejectionAndExpiryAgainstPostgres() {
        var dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V3__orchestrator_audit.sql"),
                new ClassPathResource("db/migration/V4__telegram_approval.sql"),
                new ClassPathResource("db/migration/V7__telegram_alert.sql"),
                new ClassPathResource("db/migration/V11__production_promotion.sql")).execute(dataSource);
        JdbcClient jdbc = JdbcClient.create(dataSource);
        var store = new TelegramApprovalStore(jdbc);
        var json = JsonMapper.builder().build();
        var coordinator = new OrchestratorCoordinator(mock(OpenClawAgentClient.class), new OrchestratorStateMachine(),
                new OrchestratorAuditStore(jdbc, mock(FailureAnalysisStore.class), true), json);
        var service = new TelegramApprovalService(store, mock(TelegramClient.class), coordinator, json, "demo/repo", 42, 99, 30);
        var tx = new TransactionTemplate(new JdbcTransactionManager(dataSource));
        String image = "ghcr.io/demo/repo:sha-" + "a".repeat(40);
        long approvalRun = addPass(jdbc, "approve-run", image);
        long rejectionRun = addPass(jdbc, "reject-run", image);
        long expiryRun = addPass(jdbc, "expiry-run", image);
        long unverifiedRun = addPass(jdbc, "unverified-image", null);

        store.enqueue("demo/repo", 42, 99, 30);
        store.enqueue("demo/repo", 42, 99, 30);
        assertEquals(3, jdbc.sql("SELECT count(*) FROM telegram_approval").query(Integer.class).single());
        assertEquals(image, store.reserveNotification("demo/repo", 42, 99).orElseThrow().image());
        UUID approval = approvalId(jdbc, approvalRun);
        UUID rejection = approvalId(jdbc, rejectionRun);
        UUID expiry = approvalId(jdbc, expiryRun);
        jdbc.sql("UPDATE telegram_approval SET expires_at = now() - interval '1 minute' WHERE id = :id")
                .param("id", expiry).update();

        assertTrue(tx.execute(status -> service.handle(update(98, "approve", approval))).contains("không có quyền"));
        assertTrue(tx.execute(status -> service.handle(update(99, "approve", expiry))).contains("hết hạn"));
        tx.executeWithoutResult(status -> service.handle(update(99, "approve", approval)));
        tx.executeWithoutResult(status -> service.handle(update(99, "reject", approval)));
        tx.executeWithoutResult(status -> service.handle(update(99, "reject", rejection)));
        tx.executeWithoutResult(status -> service.expirePending());

        assertEquals("PROMOTE_APPROVED", state(jdbc, approvalRun));
        assertEquals("NEEDS_HUMAN", state(jdbc, rejectionRun));
        assertEquals("NEEDS_HUMAN", state(jdbc, expiryRun));
        assertEquals("PROMOTE_PENDING", state(jdbc, unverifiedRun));
        assertEquals(image, jdbc.sql("""
                SELECT payload->>'image' FROM orchestrator_event
                 WHERE orchestrator_run_id = :run AND event = 'PROMOTION_APPROVED'
                """).param("run", approvalRun).query(String.class).single());
        assertEquals(1, jdbc.sql("""
                SELECT count(*) FROM orchestrator_event WHERE orchestrator_run_id = :run AND event LIKE 'PROMOTION_%'
                """).param("run", approvalRun).query(Integer.class).single());
        assertEquals(0, jdbc.sql("SELECT count(*) FROM telegram_alert").query(Integer.class).single());
        verifyProductionApproval(jdbc, tx, image, json, store);
        verifyRollbackNotification(jdbc, tx, image);
    }

    private void verifyProductionApproval(JdbcClient jdbc, TransactionTemplate tx, String image,
                                          JsonMapper json, TelegramApprovalStore store) {
        var audit = new OrchestratorAuditStore(jdbc, mock(FailureAnalysisStore.class), true);
        var coordinator = new OrchestratorCoordinator(mock(OpenClawAgentClient.class), new OrchestratorStateMachine(),
                audit, json);
        var telegram = mock(TelegramClient.class);
        var service = new TelegramApprovalService(store, telegram, coordinator, json, "demo/repo", 42, 99, 30);
        long run = audit.createRunIfAbsent("production-bound", "demo/repo", 152L, 1,
                OrchestratorState.TESTING, "local", "fixture").orElseThrow();
        String binding = json.createObjectNode().put("region", "ap-southeast-2")
                .put("instance_id", "i-0123456789abcdef0").put("document", "CfaDeployCiSandboxProduction")
                .put("document_version", "1").put("digest", "sha256:" + "b".repeat(64)).toString();
        tx.executeWithoutResult(status -> audit.recordProductionTestPassed(run,
                json.createObjectNode().put("tested_image", image).toString(), binding));
        store.enqueue("demo/repo", 42, 99, 30);
        UUID approval = approvalId(jdbc, run);
        tx.executeWithoutResult(status -> service.handle(update(99, "approve", approval)));
        assertEquals("PROMOTE_PENDING", state(jdbc, run));
        service.sendPendingRequest();
        var text = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(telegram).sendApproval(eq(42L), text.capture(), eq(approval));
        assertTrue(text.getValue().contains("i-0123456789abcdef0"));
        assertTrue(text.getValue().contains(image));
        assertTrue(text.getValue().contains("sha256:" + "b".repeat(64)));
        tx.executeWithoutResult(status -> service.handle(update(99, "approve", approval)));
        assertEquals("PROMOTE_APPROVED", state(jdbc, run));
        String recorded = jdbc.sql("""
                SELECT (payload->'production_binding')::text FROM orchestrator_event
                 WHERE orchestrator_run_id = :run AND event = 'PROMOTION_APPROVED'
                """).param("run", run).query(String.class).single();
        assertEquals(json.readTree(binding), json.readTree(recorded));
    }

    private void verifyRollbackNotification(JdbcClient jdbc, TransactionTemplate tx, String baseline) {
        var audit = new OrchestratorAuditStore(jdbc, mock(FailureAnalysisStore.class), true);
        long run = audit.createRunIfAbsent("rollback-run", "demo/repo", 151L, 2,
                OrchestratorState.TESTING, "local", "fixture").orElseThrow();
        tx.executeWithoutResult(status -> {
            audit.recordTransition(run, OrchestratorState.TESTING, OrchestratorEvent.TEST_FAILED,
                    OrchestratorState.TRIAGING, "test", "failed", """
                            {"output":{"test_path":"tests/counter.spec.ts",
                             "failures":[{"title":"Counter reset","error":"expected 0 received 2"}]}}
                            """);
            audit.recordTransition(run, OrchestratorState.TRIAGING, OrchestratorEvent.TRIAGE_APP_BUG,
                    OrchestratorState.ROLLING_BACK, "triage", "ok", "{}");
            audit.recordTransition(run, OrchestratorState.ROLLING_BACK, OrchestratorEvent.ROLLBACK_SUCCEEDED,
                    OrchestratorState.NEEDS_HUMAN, "deploy", "ok", """
                            {"rolled_back_to":"%s","health":"healthy"}
                            """.formatted(baseline));
        });
        var telegram = mock(TelegramClient.class);
        when(telegram.sendAlert(eq(42L), anyString())).thenThrow(new IllegalStateException("unavailable")).thenReturn(123L);
        new TelegramAlertService(jdbc, telegram, "different/repo", 42).sendPending();
        var service = new TelegramAlertService(jdbc, telegram, "demo/repo", 42);
        assertThrows(IllegalStateException.class, service::sendPending);
        service.sendPending();
        assertEquals(1, jdbc.sql("SELECT count(*) FROM telegram_alert").query(Integer.class).single());
        jdbc.sql("UPDATE telegram_alert SET next_notification_at = now() - interval '1 second'").update();
        service.sendPending();
        service.sendPending();
        assertEquals(123L, jdbc.sql("SELECT telegram_message_id FROM telegram_alert").query(Long.class).single());
        var messages = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(telegram, times(2)).sendAlert(eq(42L), messages.capture());
        String message = messages.getValue();
        assertTrue(message.contains("expected 0 received 2"));
        assertTrue(message.contains(baseline));
        assertTrue(message.contains("https://github.com/demo/repo/actions/runs/151/attempts/2"));
    }

    private long addPass(JdbcClient jdbc, String task, String image) {
        long run = jdbc.sql("""
                INSERT INTO orchestrator_run (task_id, repo_full_name, state)
                VALUES (:task, 'demo/repo', 'PROMOTE_PENDING') RETURNING id
                """).param("task", task).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO orchestrator_event (orchestrator_run_id, event, to_state, payload)
                VALUES (:run, 'TEST_PASSED', 'PROMOTE_PENDING', jsonb_build_object('tested_image', CAST(:image AS text)))
                """).param("run", run).param("image", image).update();
        return run;
    }

    private UUID approvalId(JdbcClient jdbc, long run) {
        return jdbc.sql("SELECT id FROM telegram_approval WHERE run_id = :run").param("run", run).query(UUID.class).single();
    }

    private String state(JdbcClient jdbc, long run) {
        return jdbc.sql("SELECT state FROM orchestrator_run WHERE id = :run").param("run", run).query(String.class).single();
    }

    private TelegramClient.Update update(long reviewer, String action, UUID id) {
        return new TelegramClient.Update(1, "callback", 42, reviewer, action + ":" + id);
    }
}
