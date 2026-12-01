package com.nbl.cfa.orchestrator;

import com.nbl.cfa.repo.RepoConfig;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.ObjectNode;

@Repository
class FixValidationStore {
    private final JdbcClient jdbc;
    private final OrchestratorAuditStore audit;

    FixValidationStore(JdbcClient jdbc, OrchestratorAuditStore audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    void enqueue(RepoConfig repo, String playwright, String image) {
        jdbc.sql("""
                INSERT INTO fix_validation (audit_id, candidate_sha, fix_round, playwright_run_id, image_run_id)
                SELECT f.audit_id, f.commit_sha, f.fix_round, p.id, i.id
                  FROM fix_proposal f JOIN orchestrator_run o ON o.id = f.audit_id
                  JOIN project project ON project.repo_full_name = o.repo_full_name
                  JOIN pipeline_run original ON original.project_id = project.id
                       AND original.github_run_id = o.github_run_id AND original.run_attempt = o.run_attempt
                  LEFT JOIN LATERAL (
                      SELECT r.id, r.conclusion, r.received_at, r.status FROM pipeline_run r
                       WHERE r.project_id = project.id AND lower(r.head_sha) = f.commit_sha
                         AND r.head_branch = 'ai/fix-' || f.audit_id AND r.workflow_path = :playwright
                         AND r.workflow_event = 'pull_request' AND r.pull_request_number = f.pr_number
                       ORDER BY r.github_run_id DESC, r.run_attempt DESC LIMIT 1
                  ) p ON true
                  LEFT JOIN LATERAL (
                      SELECT r.id, r.conclusion, r.received_at, r.status FROM pipeline_run r
                       WHERE r.project_id = project.id AND lower(r.head_sha) = f.commit_sha
                         AND r.head_branch = 'ai/fix-' || f.audit_id AND r.workflow_path = :image
                         AND r.workflow_event = 'push'
                         AND (r.pull_request_number IS NULL OR r.pull_request_number = f.pr_number)
                       ORDER BY r.github_run_id DESC, r.run_attempt DESC LIMIT 1
                  ) i ON true
                 WHERE o.repo_full_name = :repo AND original.head_branch = :base
                   AND o.state = 'FIX_PR_PENDING' AND f.status = 'published'
                   AND NOT EXISTS (SELECT 1 FROM fix_validation v
                                   WHERE v.audit_id = f.audit_id AND v.candidate_sha = f.commit_sha)
                   AND ((p.status = 'completed' AND p.conclusion = 'success'
                         AND i.status = 'completed' AND i.conclusion = 'success')
                     OR (p.status = 'completed' AND p.conclusion <> 'success'
                         AND (p.conclusion <> 'failure' OR p.received_at < now() - interval '2 minutes'
                              OR EXISTS (SELECT 1 FROM job_failure j WHERE j.pipeline_run_id = p.id)))
                     OR (i.status = 'completed' AND i.conclusion <> 'success'
                         AND (i.conclusion <> 'failure' OR i.received_at < now() - interval '2 minutes'
                              OR EXISTS (SELECT 1 FROM job_failure j WHERE j.pipeline_run_id = i.id))))
                ON CONFLICT DO NOTHING
                """).param("repo", repo.repoFullName()).param("base", repo.test().baseBranch())
                .param("playwright", playwright).param("image", image).update();
    }

    Optional<Job> claim() {
        UUID token = UUID.randomUUID();
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT v.id FROM fix_validation v
                    JOIN fix_proposal f ON f.audit_id = v.audit_id AND f.commit_sha = v.candidate_sha
                    JOIN orchestrator_run o ON o.id = f.audit_id
                    WHERE v.status IN ('pending','running') AND v.available_at <= now()
                      AND o.state = 'FIX_PR_PENDING'
                    ORDER BY v.id LIMIT 1 FOR UPDATE OF v SKIP LOCKED
                ), claimed AS (
                    UPDATE fix_validation v SET status = 'running', claim_token = :token,
                           available_at = now() + interval '30 minutes'
                    FROM candidate c WHERE v.id = c.id RETURNING v.*
                )
                SELECT v.*, f.pr_number, f.pr_url, o.task_id, o.repo_full_name, project.installation_id,
                       lower(original.head_sha) AS base_sha, original.head_branch AS base_branch,
                       e.payload #>> '{fix_eligibility,file}' AS file_path,
                       p.conclusion AS playwright_result, p.github_run_id AS playwright_github_id,
                       i.conclusion AS image_result, i.github_run_id AS image_github_id,
                       e.event AS source_event, test.test_path,
                       coalesce(logs.failure_log, '') AS failure_log
                  FROM claimed v JOIN fix_proposal f ON f.audit_id = v.audit_id
                  JOIN orchestrator_run o ON o.id = f.audit_id
                  JOIN orchestrator_event e ON e.id = f.source_event_id
                  JOIN project project ON project.repo_full_name = o.repo_full_name
                  JOIN pipeline_run original ON original.project_id = project.id
                       AND original.github_run_id = o.github_run_id AND original.run_attempt = o.run_attempt
                  LEFT JOIN pipeline_run p ON p.id = v.playwright_run_id
                  LEFT JOIN pipeline_run i ON i.id = v.image_run_id
                  LEFT JOIN LATERAL (
                     SELECT x.payload #>> '{output,test_path}' AS test_path FROM orchestrator_event x
                      WHERE x.orchestrator_run_id = v.audit_id AND x.event = 'TEST_FAILED' AND x.id < e.id
                      ORDER BY x.id DESC LIMIT 1
                  ) test ON true
                  LEFT JOIN LATERAL (
                     SELECT string_agg(j.cleaned_log, E'\\n' ORDER BY j.id) AS failure_log FROM job_failure j
                      WHERE j.pipeline_run_id IN (
                          CASE WHEN p.conclusion = 'failure' THEN p.id END,
                          CASE WHEN i.conclusion = 'failure' THEN i.id END)
                  ) logs ON true
                """).param("token", token).query((rs, row) -> new Job(rs.getLong("id"), token,
                rs.getLong("audit_id"), rs.getString("task_id"), rs.getString("repo_full_name"),
                rs.getObject("installation_id", Long.class), rs.getString("base_sha"), rs.getString("base_branch"),
                rs.getString("candidate_sha"), rs.getInt("fix_round"), rs.getString("file_path"),
                rs.getLong("pr_number"), rs.getString("pr_url"), rs.getString("source_event"),
                rs.getString("test_path"), rs.getString("baseline_image"), rs.getString("next_sha"),
                rs.getInt("publish_attempts"),
                rs.getString("playwright_result"), rs.getString("image_result"),
                rs.getObject("playwright_github_id", Long.class), rs.getObject("image_github_id", Long.class),
                rs.getString("failure_log"))).optional();
    }

    boolean saveBaseline(Job job, String image) {
        return jdbc.sql("""
                UPDATE fix_validation SET baseline_image = :value
                 WHERE id = :id AND claim_token = :token AND baseline_image IS NULL
                """).param("value", image).param("id", job.id()).param("token", job.token()).update() == 1;
    }

    boolean saveRetry(Job job, String sha, ObjectNode payload) {
        return jdbc.sql("""
                UPDATE fix_validation SET next_sha = :value, result = CAST(:payload AS jsonb)
                 WHERE id = :id AND claim_token = :token AND next_sha IS NULL
                """).param("value", sha).param("payload", payload.toString())
                .param("id", job.id()).param("token", job.token()).update() == 1;
    }

    void retryPublication(Job job) {
        jdbc.sql("""
                UPDATE fix_validation SET status = 'pending', claim_token = NULL,
                    available_at = now() + interval '20 seconds', publish_attempts = publish_attempts + 1
                 WHERE id = :id AND claim_token = :token
                """).param("id", job.id()).param("token", job.token()).update();
    }

    boolean ciStillCurrent(Job job, String playwright, String image) {
        return jdbc.sql("""
                WITH latest AS (
                    SELECT DISTINCT ON (r.workflow_path) r.id, r.workflow_path, r.conclusion
                      FROM pipeline_run r JOIN project p ON p.id = r.project_id
                     WHERE p.repo_full_name = :repo AND lower(r.head_sha) = :sha AND r.head_branch = :branch
                       AND ((r.workflow_path = :playwright AND r.workflow_event = 'pull_request'
                             AND r.pull_request_number = :pr)
                         OR (r.workflow_path = :image AND r.workflow_event = 'push'
                             AND (r.pull_request_number IS NULL OR r.pull_request_number = :pr)))
                     ORDER BY r.workflow_path, r.github_run_id DESC, r.run_attempt DESC
                )
                SELECT (v.playwright_run_id IS NOT DISTINCT FROM (SELECT id FROM latest WHERE workflow_path = :playwright))
                    AND (v.image_run_id IS NOT DISTINCT FROM (SELECT id FROM latest WHERE workflow_path = :image))
                    AND (CAST(:playwrightResult AS text) IS NOT DISTINCT FROM
                        (SELECT conclusion FROM latest WHERE workflow_path = :playwright))
                    AND (CAST(:imageResult AS text) IS NOT DISTINCT FROM
                        (SELECT conclusion FROM latest WHERE workflow_path = :image))
                  FROM fix_validation v WHERE v.id = :id AND v.claim_token = :token
                """).param("repo", job.repo()).param("sha", job.sha()).param("branch", job.branch())
                .param("pr", job.pr()).param("playwright", playwright).param("image", image)
                .param("playwrightResult", job.playwrightResult()).param("imageResult", job.imageResult())
                .param("id", job.id()).param("token", job.token()).query(Boolean.class).optional().orElse(false);
    }

    void discardStaleClaim(Job job) {
        jdbc.sql("""
                DELETE FROM fix_validation
                 WHERE id = :id AND claim_token = :token AND baseline_image IS NULL AND next_sha IS NULL
                """).param("id", job.id()).param("token", job.token()).update();
    }

    @Transactional
    void finish(Job job, String status, String note, ObjectNode payload) {
        if (!finishRow(job, status, payload)) {
            return;
        }
        if ("superseded".equals(status)) {
            return;
        }
        boolean passed = "review".equals(status);
        audit.recordTransition(job.auditId(), OrchestratorState.FIX_PR_PENDING,
                passed ? OrchestratorEvent.FIX_VALIDATED : OrchestratorEvent.FIX_VALIDATION_FAILED,
                passed ? OrchestratorState.FIX_REVIEW_PENDING : OrchestratorState.NEEDS_HUMAN,
                "fix", note, payload.toString());
    }

    @Transactional
    void advance(Job job, String nextSha, ObjectNode payload) {
        if (!finishRow(job, "retry", payload)) {
            return;
        }
        int updated = jdbc.sql("""
                UPDATE fix_proposal SET commit_sha = :next, fix_round = fix_round + 1, updated_at = now()
                 WHERE audit_id = :audit AND commit_sha = :previous AND fix_round < 3
                """).param("next", nextSha).param("audit", job.auditId())
                .param("previous", job.sha()).update();
        if (updated != 1) {
            throw new IllegalStateException("Fix candidate changed before retry");
        }
        audit.recordTransition(job.auditId(), OrchestratorState.FIX_PR_PENDING, OrchestratorEvent.FIX_RETRY_PUBLISHED,
                OrchestratorState.FIX_PR_PENDING, "fix", "waiting_ci", payload.toString());
    }

    private boolean finishRow(Job job, String status, ObjectNode payload) {
        return jdbc.sql("""
                UPDATE fix_validation SET status = :status, claim_token = NULL,
                       result = coalesce(result, '{}'::jsonb) || CAST(:payload AS jsonb)
                 WHERE id = :id AND claim_token = :token
                """).param("status", status).param("payload", payload.toString())
                .param("id", job.id()).param("token", job.token()).update() == 1;
    }

    record Job(long id, UUID token, long auditId, String taskId, String repo, Long installationId, String baseSha,
               String baseBranch, String sha, int round, String file, long pr, String prUrl, String source,
               String testPath, String baseline, String nextSha, int publishAttempts,
               String playwrightResult, String imageResult,
               Long playwrightRun, Long imageRun, String ciEvidence) {
        String branch() { return "ai/fix-" + auditId; }
        boolean ciPassed() { return "success".equals(playwrightResult) && "success".equals(imageResult); }
    }
}
