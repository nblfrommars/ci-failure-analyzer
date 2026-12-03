package com.nbl.cfa.orchestrator;

import com.nbl.cfa.analyzer.FailureAnalysisStore;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Lưu state hiện tại và lịch sử transition của Orchestrator. */
@Repository
public class OrchestratorAuditStore {

    private final JdbcClient jdbc;
    private final FailureAnalysisStore analyses;
    private final boolean analyzerEnabled;

    public OrchestratorAuditStore(JdbcClient jdbc, FailureAnalysisStore analyses,
                                  @Value("${cfa.analyzer.enabled:true}") boolean analyzerEnabled) {
        this.jdbc = jdbc;
        this.analyses = analyses;
        this.analyzerEnabled = analyzerEnabled;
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
        boolean notify = event == OrchestratorEvent.FIX_VALIDATED || event == OrchestratorEvent.PRODUCTION_DEPLOYED
                || (toState == OrchestratorState.NEEDS_HUMAN && event != OrchestratorEvent.PROMOTION_REJECTED
                    && event != OrchestratorEvent.PROMOTION_EXPIRED && event != OrchestratorEvent.DEPLOY_NEEDS_HUMAN);
        long eventId = transition(runId, fromState, event, toState, agentId, status, payloadJson, notify);
        if (event == OrchestratorEvent.DEPLOY_FAILED && (!analyzerEnabled || !analyses.enqueueDeploy(eventId, payloadJson))) {
            finishDeployReview(runId, false, analyzerEnabled ? "deploy_analysis_unavailable" : "deploy_analyzer_disabled", "{}");
        }
    }

    private long transition(long runId, OrchestratorState fromState, OrchestratorEvent event,
                            OrchestratorState toState, String agentId, String status, String payloadJson, boolean notify) {
        if (!updateState(runId, fromState, toState)) {
            throw new IllegalStateException("Trạng thái Orchestrator đã thay đổi: run " + runId);
        }
        return recordEvent(runId, fromState, event, toState, agentId, status, payloadJson, notify);
    }

    @Transactional
    public void finishDeployReview(long runId, boolean eligible, String status, String payloadJson) {
        if (updateState(runId, OrchestratorState.FAILED, OrchestratorState.NEEDS_HUMAN)) {
            recordEvent(runId, OrchestratorState.FAILED, OrchestratorEvent.DEPLOY_NEEDS_HUMAN,
                    OrchestratorState.NEEDS_HUMAN, "analyzer", status, payloadJson, !eligible);
        }
    }

    @Transactional
    void finishFixProposal(long runId, boolean deployFix, boolean opened, String status, String payloadJson) {
        if (opened) {
            transition(runId, OrchestratorState.NEEDS_HUMAN, OrchestratorEvent.FIX_PR_OPENED,
                    OrchestratorState.FIX_PR_PENDING, "fix", status, payloadJson, deployFix);
        } else if (deployFix && updateState(runId, OrchestratorState.NEEDS_HUMAN, OrchestratorState.NEEDS_HUMAN)) {
            recordEvent(runId, OrchestratorState.NEEDS_HUMAN, OrchestratorEvent.FIX_PROPOSAL_FAILED,
                    OrchestratorState.NEEDS_HUMAN, "fix", status, payloadJson, true);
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
                            String agentId, String status, String payloadJson, boolean notify) {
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
                .param("notify", notify)
                .param("payload", payloadJson == null ? "{}" : payloadJson)
                .query(Long.class).single();
    }
}
