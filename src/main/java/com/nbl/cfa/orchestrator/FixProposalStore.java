package com.nbl.cfa.orchestrator;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class FixProposalStore {
    private final JdbcClient jdbc;
    private final OrchestratorAuditStore audit;
    private final JsonMapper json;

    public FixProposalStore(JdbcClient jdbc, OrchestratorAuditStore audit, JsonMapper json) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.json = json;
    }

    void enqueueCandidates() {
        jdbc.sql("""
                INSERT INTO fix_proposal (audit_id, source_event_id)
                SELECT DISTINCT ON (e.orchestrator_run_id) e.orchestrator_run_id, e.id
                  FROM orchestrator_event e JOIN orchestrator_run o ON o.id = e.orchestrator_run_id
                 WHERE o.state = 'NEEDS_HUMAN' AND o.llm_profile = 'cloud'
                   AND e.event IN ('TRIAGE_APP_BUG', 'DEPLOY_NEEDS_HUMAN')
                   AND e.payload #>> '{fix_eligibility,eligible}' = 'true'
                   AND NOT EXISTS (SELECT 1 FROM fix_proposal f WHERE f.audit_id = o.id)
                 ORDER BY e.orchestrator_run_id, e.id DESC
                ON CONFLICT DO NOTHING
                """).update();
    }

    Optional<Job> claim() {
        UUID token = UUID.randomUUID();
        return jdbc.sql("""
                WITH next_job AS (
                    SELECT audit_id FROM fix_proposal
                     WHERE status IN ('pending', 'running') AND available_at <= now()
                     ORDER BY available_at, audit_id LIMIT 1 FOR UPDATE SKIP LOCKED
                ), claimed AS (
                    UPDATE fix_proposal f SET status = 'running', claim_token = :token,
                           available_at = now() + interval '30 minutes', attempts = f.attempts + 1, updated_at = now()
                      FROM next_job n WHERE f.audit_id = n.audit_id RETURNING f.*
                )
                SELECT f.*, o.repo_full_name, o.state, p.installation_id, lower(r.head_sha) AS head_sha,
                       r.head_branch, e.event,
                       e.payload #>> '{fix_eligibility,file}' AS file_path,
                       e.payload #>> '{fix_eligibility,branch}' AS fix_branch,
                       CASE WHEN e.event = 'TRIAGE_APP_BUG' THEN coalesce(failure.output, '')
                            ELSE coalesce(analysis.evidence, '') END AS evidence
                  FROM claimed f JOIN orchestrator_run o ON o.id = f.audit_id
                  JOIN orchestrator_event e ON e.id = f.source_event_id
                  LEFT JOIN project p ON p.repo_full_name = o.repo_full_name
                  LEFT JOIN pipeline_run r ON r.project_id = p.id AND r.github_run_id = o.github_run_id
                                           AND r.run_attempt = o.run_attempt
                  LEFT JOIN LATERAL (
                      SELECT (x.payload -> 'output')::text AS output
                        FROM orchestrator_event x
                       WHERE x.orchestrator_run_id = o.id AND x.id < e.id AND x.event = 'TEST_FAILED'
                       ORDER BY x.id DESC LIMIT 1
                  ) failure ON e.event = 'TRIAGE_APP_BUG'
                  LEFT JOIN LATERAL (
                      SELECT string_agg(a.evidence ->> ((line::text)::int - 1), E'\\n' ORDER BY pos) AS evidence
                        FROM failure_analysis a,
                             jsonb_array_elements(a.evidence_lines) WITH ORDINALITY refs(line, pos)
                       WHERE a.id::text = e.payload ->> 'analysis_id' AND a.status = 'ok'
                         AND a.stage = 'deploy' AND a.pipeline_run_id = r.id
                  ) analysis ON e.event = 'DEPLOY_NEEDS_HUMAN'
                """).param("token", token).query((rs, row) -> new Job(rs.getLong("audit_id"), token,
                        rs.getInt("attempts"), rs.getString("commit_sha"), rs.getString("repo_full_name"),
                        rs.getObject("installation_id", Long.class), rs.getString("head_sha"),
                        rs.getString("head_branch"), rs.getString("file_path"), rs.getString("fix_branch"),
                        rs.getString("event"), rs.getString("evidence"), rs.getString("state"))).optional();
    }

    boolean rememberCommit(Job job, String sha) {
        return jdbc.sql("""
                UPDATE fix_proposal SET commit_sha = :sha, updated_at = now()
                 WHERE audit_id = :id AND claim_token = :token AND commit_sha IS NULL
                """).param("id", job.auditId()).param("token", job.token()).param("sha", sha).update() == 1;
    }

    @Transactional
    void finish(Job job, String commitSha, Long prNumber, String prUrl, String result) {
        int updated = jdbc.sql("""
                UPDATE fix_proposal SET status = :status, pr_number = :number, pr_url = :url,
                        result = :result, claim_token = NULL, updated_at = now()
                 WHERE audit_id = :id AND claim_token = :token
                """).param("id", job.auditId()).param("token", job.token()).param("number", prNumber)
                .param("url", prUrl).param("result", result)
                .param("status", prNumber == null ? "needs_human" : "published").update();
        if (updated == 1 && prNumber != null) {
            var payload = json.createObjectNode().put("pr_number", prNumber).put("pr_url", prUrl)
                    .put("head_sha", commitSha).put("base_sha", job.baseSha()).put("branch", job.branch())
                    .put("file", job.file()).put("source", job.source());
            audit.recordTransition(job.auditId(), OrchestratorState.NEEDS_HUMAN, OrchestratorEvent.FIX_PR_OPENED,
                    OrchestratorState.FIX_PR_PENDING, "fix", "draft_opened", payload.toString());
        }
    }

    void retryPublication(Job job) {
        jdbc.sql("""
                UPDATE fix_proposal SET status = 'pending', claim_token = NULL, result = 'publish_retry',
                        available_at = now() + interval '30 seconds', updated_at = now()
                 WHERE audit_id = :id AND claim_token = :token
                """).param("id", job.auditId()).param("token", job.token()).update();
    }

    record Job(long auditId, UUID token, int attempts, String commitSha, String repo, Long installationId,
               String baseSha, String baseBranch, String file, String branch, String source, String evidence,
               String auditState) {
    }
}
