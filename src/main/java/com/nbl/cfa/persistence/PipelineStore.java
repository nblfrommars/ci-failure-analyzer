package com.nbl.cfa.persistence;

import com.nbl.cfa.webhook.WorkflowRunMessage;
import com.nbl.cfa.webhook.PushMessage;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Ghi project / pipeline_run / job_failure. Tất cả đều là upsert nên xử lý lại cùng một message không bị trùng.
 */
@Repository
public class PipelineStore {

    private final JdbcClient jdbc;

    public PipelineStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long upsertProject(String repoFullName, Long installationId) {
        return jdbc.sql("""
                        INSERT INTO project (repo_full_name, installation_id)
                        VALUES (:repo, :installationId)
                        ON CONFLICT (repo_full_name) DO UPDATE
                          SET installation_id = COALESCE(EXCLUDED.installation_id, project.installation_id)
                        RETURNING id
                        """)
                .param("repo", repoFullName)
                .param("installationId", installationId)
                .query(Long.class)
                .single();
    }

    public long upsertPipelineRun(long projectId, WorkflowRunMessage m) {
        return jdbc.sql("""
                        INSERT INTO pipeline_run (project_id, github_run_id, run_attempt, head_sha,
                                                  head_branch, pull_request_number, status, conclusion,
                                                  workflow_path, workflow_event)
                        VALUES (:projectId, :runId, :attempt, :sha, :branch, :pr, :status, :conclusion,
                                :workflowPath, :workflowEvent)
                        ON CONFLICT ON CONSTRAINT uq_pipeline_run DO UPDATE
                          SET head_sha = EXCLUDED.head_sha,
                              head_branch = EXCLUDED.head_branch,
                              pull_request_number = EXCLUDED.pull_request_number,
                              status = EXCLUDED.status,
                              conclusion = EXCLUDED.conclusion,
                              workflow_path = COALESCE(EXCLUDED.workflow_path, pipeline_run.workflow_path),
                              workflow_event = COALESCE(EXCLUDED.workflow_event, pipeline_run.workflow_event)
                        RETURNING id
                        """)
                .param("projectId", projectId)
                .param("runId", m.runId())
                .param("attempt", m.runAttempt())
                .param("sha", m.headSha())
                .param("branch", m.headBranch())
                .param("pr", m.pullRequestNumber())
                .param("status", m.status())
                .param("conclusion", m.conclusion())
                .param("workflowPath", m.workflowPath())
                .param("workflowEvent", m.workflowEvent())
                .query(Long.class)
                .single();
    }

    public Optional<ImageRun> findDeployableImageRun(String repo, String branch, String sha,
                                                      String playwrightPath, String imagePath) {
        return jdbc.sql("""
                        WITH latest AS (
                            SELECT DISTINCT ON (r.workflow_path)
                                   r.id, r.workflow_path, r.github_run_id, r.run_attempt, r.status, r.conclusion
                              FROM pipeline_run r JOIN project p ON p.id = r.project_id
                             WHERE p.repo_full_name = :repo AND r.head_branch = :branch
                               AND lower(r.head_sha) = :sha AND r.workflow_event = 'push'
                               AND r.workflow_path IN (:playwrightPath, :imagePath)
                             ORDER BY r.workflow_path, r.github_run_id DESC, r.run_attempt DESC
                        )
                        SELECT image.id, image.github_run_id, image.run_attempt
                          FROM latest image
                         WHERE image.workflow_path = :imagePath
                           AND image.status = 'completed' AND image.conclusion = 'success'
                           AND EXISTS (
                               SELECT 1 FROM latest playwright WHERE playwright.workflow_path = :playwrightPath
                                 AND playwright.status = 'completed' AND playwright.conclusion = 'success'
                           )
                        """)
                .param("repo", repo).param("branch", branch).param("sha", sha)
                .param("playwrightPath", playwrightPath).param("imagePath", imagePath)
                .query((rs, row) -> new ImageRun(rs.getLong("id"), rs.getLong("github_run_id"), rs.getInt("run_attempt")))
                .optional();
    }

    public void upsertPush(long projectId, PushMessage push) {
        jdbc.sql("""
                INSERT INTO repository_push (project_id, branch, head_sha, before_sha)
                VALUES (:project, :branch, :head, :before)
                ON CONFLICT (project_id, branch, head_sha) DO UPDATE
                SET ambiguous = repository_push.ambiguous OR repository_push.before_sha <> EXCLUDED.before_sha
                """).param("project", projectId).param("branch", push.branch())
                .param("head", push.after()).param("before", push.before()).update();
    }

    public Optional<PushRange> findPushRange(String repo, String branch, String sha) {
        return jdbc.sql("""
                SELECT r.before_sha, r.ambiguous, p.installation_id
                  FROM repository_push r JOIN project p ON p.id = r.project_id
                 WHERE p.repo_full_name = :repo AND r.branch = :branch AND r.head_sha = :sha
                """).param("repo", repo).param("branch", branch).param("sha", sha)
                .query((rs, row) -> new PushRange(rs.getString("before_sha"), rs.getBoolean("ambiguous"),
                        rs.getObject("installation_id", Long.class))).optional();
    }

    public void recordGateCheck(long pipelineRunId, String reason) {
        jdbc.sql("""
                INSERT INTO orchestrator_gate_check (pipeline_run_id, reason) VALUES (:run, :reason)
                ON CONFLICT DO NOTHING
                """).param("run", pipelineRunId).param("reason", reason).update();
    }

    public record PushRange(String before, boolean ambiguous, Long installationId) {
    }

    public record ImageRun(long pipelineRunId, long runId, int attempt) {
    }

    public long upsertJobFailure(long pipelineRunId, long githubJobId, String jobName,
                                 String failedStep, String cleanedLog, boolean flaky) {
        return jdbc.sql("""
                        INSERT INTO job_failure (pipeline_run_id, github_job_id, job_name,
                                                 failed_step, cleaned_log, is_flaky)
                        VALUES (:runId, :jobId, :name, :step, :log, :flaky)
                        ON CONFLICT ON CONSTRAINT uq_job_failure DO UPDATE
                          SET job_name = EXCLUDED.job_name,
                              failed_step = EXCLUDED.failed_step,
                              cleaned_log = EXCLUDED.cleaned_log,
                              is_flaky = EXCLUDED.is_flaky
                        RETURNING id
                        """)
                .param("runId", pipelineRunId)
                .param("jobId", githubJobId)
                .param("name", jobName)
                .param("step", failedStep)
                .param("log", cleanedLog)
                .param("flaky", flaky)
                .query(Long.class)
                .single();
    }

    public void updateClassification(long jobFailureId, String errorType, String rootCause, String keyEvidence) {
        jdbc.sql("""
                        UPDATE job_failure
                           SET error_type = :errorType,
                               root_cause = :rootCause,
                               key_evidence = :keyEvidence
                         WHERE id = :id
                        """)
                .param("errorType", errorType)
                .param("rootCause", rootCause)
                .param("keyEvidence", keyEvidence)
                .param("id", jobFailureId)
                .update();
    }
}
