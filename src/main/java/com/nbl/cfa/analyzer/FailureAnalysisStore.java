package com.nbl.cfa.analyzer;

import com.nbl.cfa.repo.RepoRegistry;
import com.nbl.cfa.worker.LogCleaner;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class FailureAnalysisStore {

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final RepoRegistry registry;

    public FailureAnalysisStore(JdbcClient jdbc, JsonMapper json, RepoRegistry registry) {
        this.jdbc = jdbc;
        this.json = json;
        this.registry = registry;
    }

    public void enqueueCi(String repo, long pipelineRunId, List<String> logs) {
        if (!usesCloud(repo)) {
            return;
        }
        jdbc.sql("""
                INSERT INTO failure_analysis (pipeline_run_id, head_sha, stage, evidence)
                SELECT id, lower(head_sha), 'ci', CAST(:evidence AS jsonb)
                  FROM pipeline_run
                 WHERE id = :run AND status = 'completed' AND conclusion = 'failure'
                   AND head_sha ~ '^[0-9a-fA-F]{40}$'
                ON CONFLICT DO NOTHING
                """).param("run", pipelineRunId).param("evidence", snapshot(String.join("\n", logs))).update();
    }

    public boolean enqueueDeploy(long eventId, String payload) {
        var output = json.readTree(payload == null ? "{}" : payload).path("output");
        String log = output.path("log").asText("") + "\n" + output.path("error").asText("");
        return jdbc.sql("""
                INSERT INTO failure_analysis (pipeline_run_id, deploy_event_id, head_sha, stage, evidence)
                SELECT r.id, e.id, lower(r.head_sha), 'deploy', CAST(:evidence AS jsonb)
                  FROM orchestrator_event e
                  JOIN orchestrator_run o ON o.id = e.orchestrator_run_id
                  JOIN project p ON p.repo_full_name = o.repo_full_name
                  JOIN pipeline_run r ON r.project_id = p.id AND r.github_run_id = o.github_run_id
                                      AND r.run_attempt = o.run_attempt
                 WHERE e.id = :event AND e.event = 'DEPLOY_FAILED' AND o.llm_profile = 'cloud'
                   AND r.head_sha ~ '^[0-9a-fA-F]{40}$'
                ON CONFLICT DO NOTHING
                """).param("event", eventId).param("evidence", snapshot(log)).update() == 1;
    }

    boolean usesCloud(String repo) {
        return registry.find(repo).filter(config -> config.enabled() && "cloud".equals(config.llmProfile())).isPresent();
    }

    Optional<Job> claim() {
        UUID token = UUID.randomUUID();
        return jdbc.sql("""
                WITH next_job AS (
                    SELECT id FROM failure_analysis
                     WHERE status = 'pending' OR (status = 'running' AND lease_until <= now())
                     ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED
                ), claimed AS (
                    UPDATE failure_analysis a
                       SET status = 'running', claim_token = :token,
                           lease_until = now() + interval '20 minutes', attempts = attempts + 1
                      FROM next_job n WHERE a.id = n.id RETURNING a.*
                )
                SELECT a.id, a.stage, a.head_sha, a.evidence::text AS evidence,
                       p.repo_full_name, r.github_run_id, r.run_attempt, e.orchestrator_run_id AS audit_id
                  FROM claimed a JOIN pipeline_run r ON r.id = a.pipeline_run_id
                  JOIN project p ON p.id = r.project_id
                  LEFT JOIN orchestrator_event e ON e.id = a.deploy_event_id
                """).param("token", token).query((rs, row) -> new Job(rs.getLong("id"), token,
                        rs.getString("stage"), rs.getString("head_sha"),
                        json.readValue(rs.getString("evidence"), new TypeReference<List<String>>() {}),
                        rs.getString("repo_full_name"), rs.getLong("github_run_id"), rs.getInt("run_attempt"),
                        rs.getObject("audit_id", Long.class))).optional();
    }

    boolean finish(Job job, Outcome outcome) {
        return jdbc.sql("""
                UPDATE failure_analysis
                   SET status = :status, summary = :summary, error_type = :errorType, cause_code = :causeCode,
                       reason = :reason, evidence_lines = CAST(:lines AS jsonb), is_flaky = :flaky,
                       completed_at = now(), lease_until = NULL, claim_token = NULL
                 WHERE id = :id AND claim_token = :token
                """).param("id", job.id()).param("token", job.token()).param("status", outcome.status())
                .param("summary", outcome.summary()).param("errorType", outcome.errorType())
                .param("causeCode", outcome.causeCode()).param("reason", outcome.reason())
                .param("lines", json.writeValueAsString(outcome.lines())).param("flaky", outcome.flaky()).update() == 1;
    }

    private String snapshot(String raw) {
        String log = LogCleaner.redactSensitive(raw);
        int start = log.offsetByCodePoints(0, Math.max(0, log.codePointCount(0, log.length()) - 6000));
        var lines = log.substring(start).lines()
                .map(String::strip).filter(line -> !line.isBlank() && !line.equals("[redacted]"))
                .map(line -> LogCleaner.truncateCharacters(line, 320)).toList();
        return json.writeValueAsString(lines.subList(Math.max(0, lines.size() - 80), lines.size()));
    }

    record Job(long id, UUID token, String stage, String headSha, List<String> evidence,
               String repo, long runId, int attempt, Long auditId) {
    }

    record Outcome(String status, String summary, String errorType, String causeCode,
                   String reason, List<Integer> lines, Boolean flaky) {
    }
}
