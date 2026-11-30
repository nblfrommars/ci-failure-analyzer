package com.nbl.cfa.orchestrator;

import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Lưu state hiện tại và lịch sử transition của Orchestrator. */
@Repository
public class OrchestratorAuditStore {

    private final JdbcClient jdbc;

    public OrchestratorAuditStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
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
        updateState(runId, fromState, toState);
        recordEvent(runId, fromState, event, toState, agentId, status, payloadJson);
    }

    private void updateState(long runId, OrchestratorState fromState, OrchestratorState state) {
        int updated = jdbc.sql("""
                        UPDATE orchestrator_run
                           SET state = :state, updated_at = now()
                         WHERE id = :id AND state = :fromState
                        """)
                .param("state", state.name())
                .param("fromState", fromState.name())
                .param("id", runId)
                .update();
        if (updated != 1) {
            throw new IllegalStateException("Trạng thái Orchestrator đã thay đổi: run " + runId);
        }
    }

    private void recordEvent(long runId, OrchestratorState fromState,
                            OrchestratorEvent event, OrchestratorState toState,
                            String agentId, String status, String payloadJson) {
        jdbc.sql("""
                        WITH recorded AS (
                            INSERT INTO orchestrator_event
                                (orchestrator_run_id, from_state, event, to_state, agent_id, status, payload)
                            VALUES (:runId, :fromState, :event, :toState, :agentId, :status, CAST(:payload AS jsonb))
                            RETURNING id
                        )
                        INSERT INTO telegram_alert (event_id)
                        SELECT id FROM recorded WHERE :notify
                        """)
                .param("runId", runId)
                .param("fromState", fromState == null ? null : fromState.name())
                .param("event", event.name())
                .param("toState", toState.name())
                .param("agentId", agentId)
                .param("status", status)
                .param("notify", event == OrchestratorEvent.DEPLOY_FAILED
                        || (toState == OrchestratorState.NEEDS_HUMAN
                            && event != OrchestratorEvent.PROMOTION_REJECTED
                            && event != OrchestratorEvent.PROMOTION_EXPIRED))
                .param("payload", payloadJson == null ? "{}" : payloadJson)
                .update();
    }
}
