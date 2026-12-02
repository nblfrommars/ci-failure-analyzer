package com.nbl.cfa.production;

import com.nbl.cfa.orchestrator.OrchestratorAuditStore;
import com.nbl.cfa.orchestrator.OrchestratorEvent;
import com.nbl.cfa.orchestrator.OrchestratorState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Repository
class ProductionJobs {
    private final JdbcClient jdbc;
    private final OrchestratorAuditStore audit;
    private final JsonMapper json;

    ProductionJobs(JdbcClient jdbc, OrchestratorAuditStore audit, JsonMapper json) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.json = json;
    }

    @Transactional
    public Optional<Job> claim(String repo, String document) {
        var claimed = jdbc.sql("""
                WITH locked AS MATERIALIZED (SELECT pg_try_advisory_xact_lock(483180112) AS ok),
                candidate AS (
                    SELECT a.id FROM telegram_approval a
                    JOIN orchestrator_run r ON r.id = a.run_id
                    CROSS JOIN locked
                    WHERE locked.ok AND r.repo_full_name = :repo AND r.state = 'PROMOTE_APPROVED'
                      AND a.decision = 'APPROVED' AND a.notified_at IS NOT NULL
                      AND a.production_binding IS NOT NULL AND a.production_status IS NULL
                      AND a.production_binding->>'document' = :document
                      AND r.production_binding = a.production_binding
                      AND NOT EXISTS (
                          SELECT 1 FROM telegram_approval active
                          WHERE active.production_status IN ('sending', 'submitted', 'uncertain')
                      )
                      AND EXISTS (
                          SELECT 1 FROM orchestrator_event e
                          WHERE e.orchestrator_run_id = a.run_id AND e.event = 'PROMOTION_APPROVED'
                            AND e.payload->>'approval_id' = a.id::text AND e.payload->>'image' = a.image
                            AND e.payload->'production_binding' = a.production_binding
                      )
                    ORDER BY a.decided_at, a.run_id LIMIT 1 FOR UPDATE OF a SKIP LOCKED
                )
                UPDATE telegram_approval a SET production_status = 'sending', production_updated_at = now()
                FROM candidate c WHERE a.id = c.id
                RETURNING a.id, a.run_id, a.image, a.production_binding, a.production_status,
                          a.production_command_id, a.production_updated_at, a.expires_at
                """).param("repo", repo).param("document", document).query(this::read).optional();
        claimed.ifPresent(job -> audit.recordTransition(job.runId, OrchestratorState.PROMOTE_APPROVED,
                OrchestratorEvent.START_PRODUCTION, OrchestratorState.PRODUCTION_DEPLOYING,
                null, "claimed", payload(job, null)));
        return claimed;
    }

    Optional<Job> active() {
        return jdbc.sql("""
                SELECT id, run_id, image, production_binding, production_status, production_command_id,
                       production_updated_at, expires_at
                FROM telegram_approval WHERE production_status IN ('sending', 'submitted')
                """).query(this::read).optional();
    }

    @Transactional
    public void submitted(Job job, UUID commandId) {
        int rows = jdbc.sql("""
                UPDATE telegram_approval SET production_status = 'submitted', production_command_id = :command,
                       production_updated_at = now()
                WHERE id = :id AND production_status = 'sending'
                """).param("id", job.id).param("command", commandId).update();
        if (rows == 1) {
            audit.recordTransition(job.runId, OrchestratorState.PRODUCTION_DEPLOYING,
                    OrchestratorEvent.PRODUCTION_COMMAND_SUBMITTED, OrchestratorState.PRODUCTION_DEPLOYING,
                    null, "submitted", payload(job, commandId));
        }
    }

    @Transactional
    public void finish(Job job, String status, String reason) {
        int rows = jdbc.sql("""
                UPDATE telegram_approval SET production_status = :status, production_updated_at = now()
                WHERE id = :id AND production_status = :previous
                """).param("status", status).param("id", job.id).param("previous", job.status).update();
        if (rows == 1) {
            boolean deployed = "deployed".equals(status);
            audit.recordTransition(job.runId, OrchestratorState.PRODUCTION_DEPLOYING,
                    deployed ? OrchestratorEvent.PRODUCTION_DEPLOYED : OrchestratorEvent.PRODUCTION_FAILED,
                    deployed ? OrchestratorState.PRODUCTION_DEPLOYED : OrchestratorState.NEEDS_HUMAN,
                    null, reason, payload(job, job.commandId));
        }
    }

    private String payload(Job job, UUID commandId) {
        var payload = json.createObjectNode().put("approval_id", job.id.toString()).put("image", job.image);
        payload.set("production_binding", job.binding);
        if (commandId != null) {
            payload.put("command_id", commandId.toString());
        }
        return payload.toString();
    }

    private Job read(ResultSet row, int index) throws SQLException {
        return new Job(row.getObject("id", UUID.class), row.getLong("run_id"), row.getString("image"),
                json.readTree(row.getString("production_binding")), row.getString("production_status"),
                row.getObject("production_command_id", UUID.class),
                row.getObject("production_updated_at", OffsetDateTime.class), row.getObject("expires_at", OffsetDateTime.class));
    }

    record Job(UUID id, long runId, String image, JsonNode binding, String status, UUID commandId,
               OffsetDateTime updatedAt, OffsetDateTime expiresAt) {}
}
