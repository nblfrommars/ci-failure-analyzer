package com.nbl.cfa.approval;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "cfa.telegram.enabled", havingValue = "true")
class TelegramAlertService {
    private final JdbcClient jdbc;
    private final TelegramClient telegram;
    private final String repo;
    private final long chatId;

    TelegramAlertService(JdbcClient jdbc, TelegramClient telegram,
                         @Value("${cfa.orchestrator.demo-repo}") String repo,
                         @Value("${cfa.telegram.chat-id:0}") long chatId) {
        this.jdbc = jdbc;
        this.telegram = telegram;
        this.repo = repo;
        this.chatId = chatId;
    }

    void sendPending() {
        jdbc.sql("""
                WITH candidate AS (
                    SELECT a.event_id
                      FROM telegram_alert a
                      JOIN orchestrator_event e ON e.id = a.event_id
                      JOIN orchestrator_run r ON r.id = e.orchestrator_run_id
                     WHERE r.repo_full_name = :repo AND a.notified_at IS NULL AND e.event <> 'DEPLOY_FAILED'
                       AND a.next_notification_at <= clock_timestamp()
                     ORDER BY a.next_notification_at, a.event_id LIMIT 1 FOR UPDATE OF a SKIP LOCKED
                ), claimed AS (
                    UPDATE telegram_alert a SET next_notification_at = clock_timestamp() + interval '30 seconds'
                      FROM candidate WHERE a.event_id = candidate.event_id RETURNING a.event_id
                )
                SELECT e.id, e.event, e.status, r.id AS audit_id, r.github_run_id, r.run_attempt,
                       e.payload->>'failed_image' AS failed_image, e.payload->>'rolled_back_to' AS rolled_back_to,
                       e.payload->>'expected_image' AS expected_image,
                       e.payload->>'pr_url' AS pr_url, e.payload->>'tested_image' AS tested_image,
                       e.payload->>'cause_code' AS cause_code,
                       e.payload->>'evidence' AS fix_evidence,
                       e.payload->>'command_id' AS command_id,
                       e.payload #>> '{production_binding,instance_id}' AS production_instance,
                       e.payload #>> '{production_binding,digest}' AS production_digest,
                       failure.payload->'output'->>'test_path' AS test_path,
                       failure.payload->'output'->'failures'->0->>'title' AS test_title,
                       failure.payload->'output'->'failures'->0->>'error' AS test_error,
                       failure.payload->'output'->>'artifact_ref' AS artifact_ref
                  FROM claimed c JOIN orchestrator_event e ON e.id = c.event_id
                  JOIN orchestrator_run r ON r.id = e.orchestrator_run_id
                  LEFT JOIN LATERAL (
                      SELECT f.payload FROM orchestrator_event f
                       WHERE f.orchestrator_run_id = r.id AND f.event = 'TEST_FAILED' AND f.id < e.id
                       ORDER BY f.id DESC LIMIT 1
                  ) failure ON true
                """).param("repo", repo).query((rs, row) -> {
            String event = rs.getString("event");
            boolean rollback = event.startsWith("ROLLBACK_");
            boolean restored = "ROLLBACK_SUCCEEDED".equals(event);
            String title = switch (event) {
                case "FIX_PR_OPENED" -> "Đã mở draft PR sửa lỗi deploy";
                case "FIX_VALIDATED" -> "Bản sửa sẵn sàng duyệt";
                case "DEPLOY_NEEDS_HUMAN", "FIX_PROPOSAL_FAILED" -> "Lỗi deploy cần người xử lý";
                case "PRODUCTION_DEPLOYED" -> "Production đã triển khai";
                case "PRODUCTION_FAILED" -> "Production cần người xử lý";
                default -> rollback ? "APP_BUG" : "Cần người xử lý";
            };
            var text = new StringBuilder(title);
            text.append(" · ").append(repo).append("\nAudit #").append(rs.getLong("audit_id"))
                    .append(" · ").append(event).append(" (").append(rs.getString("status")).append(")");
            long run = rs.getLong("github_run_id");
            if (run > 0) {
                text.append("\nhttps://github.com/").append(repo).append("/actions/runs/").append(run);
                int attempt = rs.getInt("run_attempt");
                if (attempt > 0) {
                    text.append("/attempts/").append(attempt);
                }
            }
            if (rollback) {
                append(text, "Image lỗi", rs.getString("failed_image"));
                append(text, restored ? "Staging đã khôi phục" : "Image rollback dự kiến",
                        rs.getString(restored ? "rolled_back_to" : "expected_image"));
            }
            append(text, "Test", rs.getString("test_title"));
            append(text, "Spec", rs.getString("test_path"));
            append(text, "Bằng chứng đã lọc", rs.getString("test_error"));
            append(text, "Artifact", rs.getString("artifact_ref"));
            append(text, "Draft PR", rs.getString("pr_url"));
            append(text, "Mã nguyên nhân", rs.getString("cause_code"));
            append(text, "Image ứng viên", rs.getString("tested_image"));
            append(text, "Bằng chứng ứng viên", rs.getString("fix_evidence"));
            append(text, "EC2", rs.getString("production_instance"));
            append(text, "Digest production", rs.getString("production_digest"));
            append(text, "SSM command ID", rs.getString("command_id"));
            return new Alert(rs.getLong("id"), text.toString());
        }).optional().ifPresent(alert -> {
            long messageId = telegram.sendAlert(chatId, alert.text());
            jdbc.sql("""
                    UPDATE telegram_alert SET notified_at = clock_timestamp(), telegram_message_id = :messageId
                     WHERE event_id = :event AND notified_at IS NULL
                    """).param("messageId", messageId).param("event", alert.id()).update();
        });
    }

    private static void append(StringBuilder text, String label, String value) {
        if (value != null && !value.isBlank()) {
            text.append("\n").append(label).append(" — ").append(value, 0, Math.min(value.length(), 800));
        }
    }

    private record Alert(long id, String text) {}
}
