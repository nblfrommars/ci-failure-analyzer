package com.nbl.cfa.analyzer;

import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class FailureStatistics {

    private final JdbcClient jdbc;

    public FailureStatistics(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Cause> topCauses(String repo, OffsetDateTime from, OffsetDateTime until) {
        return jdbc.sql("""
                WITH per_run AS (
                    SELECT DISTINCT ON (a.stage, a.cause_code, r.github_run_id)
                           a.stage, a.cause_code, r.github_run_id, r.run_attempt,
                           e.orchestrator_run_id AS audit_id, a.created_at, a.id
                      FROM failure_analysis a
                      JOIN pipeline_run r ON r.id = a.pipeline_run_id
                      JOIN project p ON p.id = r.project_id
                      LEFT JOIN orchestrator_event e ON e.id = a.deploy_event_id
                     WHERE p.repo_full_name = :repo AND a.status = 'ok' AND a.cause_code IS NOT NULL
                       AND a.created_at >= :from AND a.created_at < :until
                     ORDER BY a.stage, a.cause_code, r.github_run_id, a.created_at DESC, a.id DESC
                ), ranked AS (
                    SELECT *, count(*) OVER cause AS run_count,
                           row_number() OVER (cause ORDER BY created_at DESC, id DESC) AS latest
                      FROM per_run
                    WINDOW cause AS (PARTITION BY stage, cause_code)
                )
                SELECT stage, cause_code, run_count, github_run_id, run_attempt, audit_id
                  FROM ranked WHERE latest = 1
                 ORDER BY run_count DESC, stage, cause_code LIMIT 10
                """).param("repo", repo).param("from", from).param("until", until)
                .query((rs, row) -> new Cause(rs.getString("stage"), rs.getString("cause_code"),
                        rs.getLong("run_count"), rs.getLong("github_run_id"), rs.getInt("run_attempt"),
                        rs.getObject("audit_id", Long.class))).list();
    }

    public record Cause(String stage, String code, long count, long runId, int attempt, Long auditId) {
    }
}
