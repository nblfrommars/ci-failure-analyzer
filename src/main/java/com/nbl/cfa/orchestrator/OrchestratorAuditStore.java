package com.nbl.cfa.orchestrator;

import com.nbl.cfa.analyzer.FailureAnalysisStore;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Lưu state hiện tại và lịch sử transition của Orchestrator. */
@Repository
public class OrchestratorAuditStore {

    private final JdbcClient jdbc;
    private final FailureAnalysisStore analyses;

    public OrchestratorAuditStore(JdbcClient jdbc, FailureAnalysisStore analyses) {
        this.jdbc = jdbc;
        this.analyses = analyses;
    }

    public Optional<Long> createRunIfAbsent(String taskId, String repoFullName, Long githubRunId,
                          Integer runAttempt, OrchestratorState initialState,
                          String llmProfile, String llmModel) {
        return jdbc.sql("""
                        INSERT INTO orchestrator_run
                            (task_id, repo_full_name, github_run_id, run_attempt,
                             state, llm_profile, llm_model)
                        VALUES (:taskId, :repo, :runId, :attempt, :state, :profile, :model)
                        ON CONFLICT (task_id) DO NOTHING
                        RETURNING id
                        """)
                .param("taskId", taskId)
                .param("repo", repoFullName)
                .param("runId", githubRunId)
                .param("attempt", runAttempt)
                .param("state", initialState.name())
                .param("profile", llmProfile)
                .param("model", llmModel)
                .query(Long.class)
                .optional();
    }

    @Transactional
    public void recordTransition(long runId, OrchestratorState fromState, OrchestratorEvent event,
                                 OrchestratorState toState, String agentId, String status, String payloadJson) {
        if (!updateState(runId, fromState, toState)) {
            throw new IllegalStateException("Trạng thái Orchestrator đã thay đổi: run " + runId);
        }
        long eventId = recordEvent(runId, fromState, event, toState, agentId, status, payloadJson);
        if (event == OrchestratorEvent.DEPLOY_FAILED) {
            analyses.enqueueDeploy(eventId, payloadJson);
        }
    }

    @Transactional
    public void finishDeployReview(long runId, String status, String payloadJson) {
        if (updateState(runId, OrchestratorState.FAILED, OrchestratorState.NEEDS_HUMAN)) {
            recordEvent(runId, OrchestratorState.FAILED, OrchestratorEvent.DEPLOY_NEEDS_HUMAN,
                    OrchestratorState.NEEDS_HUMAN, "analyzer", status, payloadJson);
        }
    }

    @Transactional
    public void recordProductionTestPassed(long runId, String payload, String binding) {
        recordTransition(runId, OrchestratorState.TESTING, OrchestratorEvent.TEST_PASSED,
                OrchestratorState.PROMOTE_PENDING, "test", "ok", payload);
        jdbc.sql("UPDATE orchestrator_run SET production_binding = CAST(:binding AS jsonb) WHERE id = :id")
                .param("binding", binding).param("id", runId).update();
    }

    private boolean updateState(long runId, OrchestratorState fromState, OrchestratorState state) {
        return jdbc.sql("""
                        UPDATE orchestrator_run
                           SET state = :state, updated_at = now()
                         WHERE id = :id AND state = :fromState
                        """)
                .param("state", state.name())
                .param("fromState", fromState.name())
                .param("id", runId)
                .update() == 1;
    }

    private long recordEvent(long runId, OrchestratorState fromState,
                            OrchestratorEvent event, OrchestratorState toState,
                            String agentId, String status, String payloadJson) {
        return jdbc.sql("""
                        WITH recorded AS (
                            INSERT INTO orchestrator_event
                                (orchestrator_run_id, from_state, event, to_state, agent_id, status, payload)
                            VALUES (:runId, :fromState, :event, :toState, :agentId, :status, CAST(:payload AS jsonb))
                            RETURNING id
                        ), alert AS (
                            INSERT INTO telegram_alert (event_id)
                            SELECT id FROM recorded WHERE :notify
                        )
                        SELECT id FROM recorded
                        """)
                .param("runId", runId)
                .param("fromState", fromState == null ? null : fromState.name())
                .param("event", event.name())
                .param("toState", toState.name())
                .param("agentId", agentId)
                .param("status", status)
                .param("notify", event == OrchestratorEvent.DEPLOY_FAILED || event == OrchestratorEvent.FIX_VALIDATED
                        || event == OrchestratorEvent.PRODUCTION_DEPLOYED
                        || (toState == OrchestratorState.NEEDS_HUMAN
                            && event != OrchestratorEvent.PROMOTION_REJECTED
                            && event != OrchestratorEvent.PROMOTION_EXPIRED
                            && event != OrchestratorEvent.DEPLOY_NEEDS_HUMAN))
                .param("payload", payloadJson == null ? "{}" : payloadJson)
                .query(Long.class).single();
    }
}
