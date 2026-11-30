package com.nbl.cfa.approval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.UUID;
import com.nbl.cfa.orchestrator.OpenClawAgentClient;
import com.nbl.cfa.orchestrator.OrchestratorAuditStore;
import com.nbl.cfa.orchestrator.OrchestratorCoordinator;
import com.nbl.cfa.orchestrator.OrchestratorStateMachine;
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
                new ClassPathResource("db/migration/V4__telegram_approval.sql")).execute(dataSource);
        JdbcClient jdbc = JdbcClient.create(dataSource);
        var store = new TelegramApprovalStore(jdbc);
        var json = JsonMapper.builder().build();
        var coordinator = new OrchestratorCoordinator(mock(OpenClawAgentClient.class), new OrchestratorStateMachine(),
                new OrchestratorAuditStore(jdbc), json);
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
