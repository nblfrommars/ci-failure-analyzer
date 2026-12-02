package com.nbl.cfa.approval;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class TelegramApprovalStore {

    private final JdbcClient jdbc;

    TelegramApprovalStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void enqueue(String repo, long chatId, long reviewerId, long timeoutMinutes) {
        jdbc.sql("""
                INSERT INTO telegram_approval (run_id, image, chat_id, reviewer_id, expires_at, production_binding)
                SELECT r.id, e.payload->>'tested_image', :chat, :reviewer,
                       e.created_at + :minutes * INTERVAL '1 minute', r.production_binding
                  FROM orchestrator_run r
                  JOIN orchestrator_event e ON e.orchestrator_run_id = r.id
                 WHERE r.repo_full_name = :repo AND r.state = 'PROMOTE_PENDING'
                   AND e.event = 'TEST_PASSED' AND e.payload->>'tested_image' IS NOT NULL
                ON CONFLICT (run_id) DO NOTHING
                """).param("repo", repo).param("chat", chatId).param("reviewer", reviewerId)
                .param("minutes", timeoutMinutes).update();
    }

    Optional<Request> reserveNotification(String repo, long chatId, long reviewerId) {
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT a.id FROM telegram_approval a JOIN orchestrator_run r ON r.id = a.run_id
                     WHERE r.repo_full_name = :repo AND r.state = 'PROMOTE_PENDING'
                       AND a.chat_id = :chat AND a.reviewer_id = :reviewer
                       AND a.decision IS NULL AND a.notified_at IS NULL
                       AND a.expires_at > clock_timestamp() AND a.next_notification_at <= clock_timestamp()
                     ORDER BY a.next_notification_at, a.id LIMIT 1 FOR UPDATE OF a SKIP LOCKED
                )
                UPDATE telegram_approval a SET next_notification_at = clock_timestamp() + INTERVAL '30 seconds'
                  FROM candidate, orchestrator_run r
                 WHERE a.id = candidate.id AND r.id = a.run_id
                RETURNING a.id, a.run_id, a.image, a.expires_at, r.task_id, r.repo_full_name, a.production_binding
                """).param("repo", repo).param("chat", chatId).param("reviewer", reviewerId)
                .query(this::request).optional();
    }

    void markNotified(UUID id) {
        jdbc.sql("UPDATE telegram_approval SET notified_at = clock_timestamp() WHERE id = :id")
                .param("id", id).update();
    }

    Optional<Request> decide(UUID id, String repo, long chatId, long reviewerId, String decision) {
        return jdbc.sql("""
                UPDATE telegram_approval a SET decision = :decision, decided_at = clock_timestamp()
                  FROM orchestrator_run r
                 WHERE a.id = :id AND a.chat_id = :chat AND a.reviewer_id = :reviewer
                   AND a.decision IS NULL AND a.expires_at > clock_timestamp()
                   AND (a.production_binding IS NULL OR a.notified_at IS NOT NULL)
                   AND r.id = a.run_id AND r.repo_full_name = :repo AND r.state = 'PROMOTE_PENDING'
                RETURNING a.id, a.run_id, a.image, a.expires_at, r.task_id, r.repo_full_name, a.production_binding
                """).param("id", id).param("repo", repo).param("chat", chatId).param("reviewer", reviewerId)
                .param("decision", decision).query(this::request).optional();
    }

    List<Request> expire(String repo) {
        return jdbc.sql("""
                UPDATE telegram_approval a SET decision = 'EXPIRED', decided_at = clock_timestamp()
                  FROM orchestrator_run r
                 WHERE a.decision IS NULL AND a.expires_at <= clock_timestamp()
                   AND r.id = a.run_id AND r.repo_full_name = :repo AND r.state = 'PROMOTE_PENDING'
                RETURNING a.id, a.run_id, a.image, a.expires_at, r.task_id, r.repo_full_name, a.production_binding
                """).param("repo", repo).query(this::request).list();
    }

    private Request request(ResultSet rs, int row) throws SQLException {
        return new Request(rs.getObject("id", UUID.class), rs.getLong("run_id"), rs.getString("image"),
                rs.getObject("expires_at", OffsetDateTime.class), rs.getString("task_id"),
                rs.getString("repo_full_name"), rs.getString("production_binding"));
    }

    record Request(UUID id, long runId, String image, OffsetDateTime expiresAt, String taskId, String repo,
                   String productionBinding) {
        Request(UUID id, long runId, String image, OffsetDateTime expiresAt, String taskId, String repo) {
            this(id, runId, image, expiresAt, taskId, repo, null);
        }
    }
}
