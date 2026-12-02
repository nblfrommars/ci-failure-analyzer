package com.nbl.cfa.production;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.nbl.cfa.TestcontainersConfiguration;
import com.nbl.cfa.orchestrator.OrchestratorAuditStore;
import com.nbl.cfa.orchestrator.OrchestratorEvent;
import com.nbl.cfa.orchestrator.OrchestratorState;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(properties = {"cfa.production.enabled=false", "cfa.telegram.enabled=false",
        "cfa.analyzer.enabled=false", "cfa.orchestrator.enabled=false"})
@Import(TestcontainersConfiguration.class)
@Transactional
class ProductionPromotionIntegrationTest {
    private static final String REPO = "nblfrommars/ci-sandbox";
    private static final String INSTANCE = "i-0123456789abcdef0";
    private static final String DOCUMENT = "CfaDeployCiSandboxProduction";
    private static final String COMMIT = "a".repeat(40);
    private static final String DIGEST = "sha256:" + "b".repeat(64);
    private static final String IMAGE = "ghcr.io/" + REPO + ":sha-" + COMMIT;
    private static final UUID COMMAND = UUID.fromString("11223344-5566-7788-99aa-bbccddeeff00");

    @Autowired ApplicationContext context;
    @Autowired ProductionJobs jobs;
    @Autowired JdbcClient jdbc;
    @Autowired OrchestratorAuditStore audit;
    @Autowired JsonMapper json;

    private final DeploymentCli cli = mock(DeploymentCli.class);
    private final ProductionTarget target = new ProductionTarget(true, REPO, "ap-southeast-2",
            INSTANCE, DOCUMENT, "1", "cfa-production", "fake-aws");

    @Test
    void keepsOldApprovalsAndRejectionsOutsideTheDispatchPath() {
        assertEquals(1, jdbc.sql("SELECT count(*) FROM flyway_schema_history WHERE version = '11' AND success")
                .query(Integer.class).single());
        assertTrue(context.getBeansOfType(ProductionWorker.class).isEmpty());
        long legacy = approval("legacy", null, "APPROVED", false);
        long rejected = approval("rejected", binding(), "REJECTED", false);
        long expired = approval("expired", binding(), "APPROVED", true);
        long unapproved = approval("unapproved", binding(), null, false);

        worker().run();
        worker().run();

        verifyNoInteractions(cli);
        assertEquals("PROMOTE_APPROVED", state(legacy));
        assertEquals("NEEDS_HUMAN", state(rejected));
        assertEquals("NEEDS_HUMAN", state(expired));
        assertEquals("PROMOTE_PENDING", state(unapproved));
        assertEquals("production_approval_expired", eventStatus(expired, "PRODUCTION_FAILED"));
    }

    @Test
    void sendsExactApprovedImageOnceAndResumesByCommandId() {
        long run = approval("approved", binding(), "APPROVED", false);
        when(cli.run(argThat(args -> args != null && "send-command".equals(args.get(2))), eq(25)))
                .thenReturn(json.writeValueAsString(COMMAND));
        when(cli.run(argThat(args -> args != null && "get-command-invocation".equals(args.get(2))), eq(25))).thenReturn(
                invocation("InProgress", -1, "", ""),
                invocation("Success", 0, "status=deployed\ncommit=" + COMMIT + "\nimage=ghcr.io/" + REPO + "@" + DIGEST, ""));

        worker().run();
        assertEquals("PRODUCTION_DEPLOYING", state(run));
        assertEquals(COMMAND, jdbc.sql("SELECT production_command_id FROM telegram_approval WHERE run_id = :run")
                .param("run", run).query(UUID.class).single());
        worker().run();
        worker().run();
        worker().run();

        assertEquals("PRODUCTION_DEPLOYED", state(run));
        assertEquals("healthy", eventStatus(run, "PRODUCTION_DEPLOYED"));
        verify(cli, times(1)).run(eq(List.of("fake-aws", "ssm", "send-command", "--document-name", DOCUMENT,
                "--document-version", "1", "--instance-ids", INSTANCE, "--timeout-seconds", "60",
                "--comment", "CFA audit " + run, "--parameters", "CommitSha=" + COMMIT + ",ImageDigest=" + DIGEST,
                "--query", "Command.CommandId", "--profile", "cfa-production", "--region", "ap-southeast-2",
                "--output", "json", "--no-cli-pager", "--no-cli-auto-prompt", "--cli-connect-timeout", "5",
                "--cli-read-timeout", "10")), eq(25));
        assertEquals(1, jdbc.sql("""
                SELECT count(*) FROM telegram_alert a JOIN orchestrator_event e ON e.id = a.event_id
                WHERE e.orchestrator_run_id = :run AND e.event = 'PRODUCTION_DEPLOYED'
                """).param("run", run).query(Integer.class).single());
    }

    @Test
    void smokeWorkerOnlyClaimsApprovalForTheSmokeDocument() {
        var smoke = new ProductionTarget(true, REPO, "ap-southeast-2", INSTANCE,
                ProductionTarget.ROLLBACK_DOCUMENT, "1", "cfa-rollback-smoke", "fake-aws");
        long production = approval("normal-approval", binding(), "APPROVED", false);
        var smokeBinding = json.createObjectNode();
        smoke.bind(smokeBinding, DIGEST);
        long rollback = approval("smoke-approval", smokeBinding, "APPROVED", false);
        when(cli.run(anyList(), eq(25))).thenReturn(json.writeValueAsString(COMMAND));

        new ProductionWorker(jobs, smoke, cli, json).run();

        assertEquals("PROMOTE_APPROVED", state(production));
        assertEquals("PRODUCTION_DEPLOYING", state(rollback));
        verify(cli).run(argThat(args -> args.contains(ProductionTarget.ROLLBACK_DOCUMENT)
                && args.contains("cfa-rollback-smoke")), eq(25));
    }

    @Test
    void recordsConfirmedRollbackAndDoesNotReplayTheSend() {
        long run = approval("rollback", binding(), "APPROVED", false);
        when(cli.run(anyList(), eq(25))).thenReturn(json.writeValueAsString(COMMAND),
                invocation("Failed", 7, "", "status=deploy_failed_rolled_back\n"));

        worker().run();
        worker().run();
        worker().run();

        assertEquals("NEEDS_HUMAN", state(run));
        assertEquals("deploy_failed_rolled_back", eventStatus(run, "PRODUCTION_FAILED"));
        verify(cli, times(2)).run(anyList(), eq(25));
    }

    @Test
    void rejectsChangedTargetAndBlocksNewSendsAfterAnAmbiguousSend() {
        long changed = approval("changed-target", binding().put("document_version", "2"), "APPROVED", false);
        worker().run();
        assertEquals("production_binding_invalid", eventStatus(changed, "PRODUCTION_FAILED"));
        verifyNoInteractions(cli);

        long uncertain = approval("uncertain", binding(), "APPROVED", false);
        long subsequent = approval("next", binding(), "APPROVED", false);
        when(cli.run(anyList(), eq(25))).thenThrow(new IllegalStateException("network timeout"));
        worker().run();
        worker().run();

        assertEquals("NEEDS_HUMAN", state(uncertain));
        assertEquals("ssm_send_unconfirmed", eventStatus(uncertain, "PRODUCTION_FAILED"));
        assertEquals("PROMOTE_APPROVED", state(subsequent));
        verify(cli).run(anyList(), eq(25));
    }

    private ProductionWorker worker() {
        return new ProductionWorker(jobs, target, cli, json);
    }

    private ObjectNode binding() {
        var binding = json.createObjectNode();
        target.bind(binding, DIGEST);
        return binding;
    }

    private long approval(String task, ObjectNode binding, String decision, boolean expired) {
        long run = audit.createRunIfAbsent(task, REPO, null, null, OrchestratorState.TESTING,
                "cloud", "fixture").orElseThrow();
        String testPayload = json.createObjectNode().put("tested_image", IMAGE).toString();
        if (binding == null) {
            audit.recordTransition(run, OrchestratorState.TESTING, OrchestratorEvent.TEST_PASSED,
                    OrchestratorState.PROMOTE_PENDING, "test", "ok", testPayload);
        } else {
            audit.recordProductionTestPassed(run, testPayload, binding.toString());
        }
        UUID id = jdbc.sql("""
                INSERT INTO telegram_approval (run_id, image, chat_id, reviewer_id, expires_at,
                    notified_at, decision, decided_at, production_binding)
                VALUES (:run, :image, 42, 99, now() + :minutes * interval '1 minute',
                    now(), :decision, now(), CAST(:binding AS jsonb)) RETURNING id
                """).param("run", run).param("image", IMAGE).param("minutes", expired ? -1 : 30)
                .param("decision", decision).param("binding", binding == null ? null : binding.toString())
                .query(UUID.class).single();
        if (decision != null) {
            boolean approved = "APPROVED".equals(decision);
            var evidence = json.createObjectNode().put("approval_id", id.toString()).put("image", IMAGE);
            if (binding != null) {
                evidence.set("production_binding", binding);
            }
            audit.recordTransition(run, OrchestratorState.PROMOTE_PENDING,
                    approved ? OrchestratorEvent.PROMOTION_APPROVED : OrchestratorEvent.PROMOTION_REJECTED,
                    approved ? OrchestratorState.PROMOTE_APPROVED : OrchestratorState.NEEDS_HUMAN,
                    null, approved ? "approved" : "rejected", evidence.toString());
        }
        return run;
    }

    private String invocation(String status, int responseCode, String stdout, String stderr) {
        return json.createObjectNode().put("CommandId", COMMAND.toString()).put("InstanceId", INSTANCE)
                .put("DocumentName", DOCUMENT).put("DocumentVersion", "1").put("Status", status)
                .put("ResponseCode", responseCode).put("StandardOutputContent", stdout)
                .put("StandardErrorContent", stderr).toString();
    }

    private String state(long run) {
        return jdbc.sql("SELECT state FROM orchestrator_run WHERE id = :run")
                .param("run", run).query(String.class).single();
    }

    private String eventStatus(long run, String event) {
        return jdbc.sql("SELECT status FROM orchestrator_event WHERE orchestrator_run_id = :run AND event = :event")
                .param("run", run).param("event", event).query(String.class).single();
    }
}
