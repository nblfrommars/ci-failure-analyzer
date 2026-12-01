package com.nbl.cfa.approval;

import com.nbl.cfa.analyzer.FailureStatistics;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "cfa.telegram.enabled", havingValue = "true")
class TelegramFailureStatistics {

    private static final Pattern COMMAND = Pattern.compile(
            "^/failure_stats(?:@[A-Za-z0-9_]+)?(?:\\s+(.*))?$");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Map<String, String> CAUSES = Map.ofEntries(
            Map.entry("registry_auth", "Xác thực registry"), Map.entry("registry_pull", "Kéo image từ registry"),
            Map.entry("docker_daemon", "Kết nối Docker daemon"), Map.entry("healthcheck_failed", "Health check thất bại"),
            Map.entry("missing_config", "Thiếu cấu hình"), Map.entry("provider_rate_limit", "Giới hạn của nhà cung cấp"),
            Map.entry("network_error", "Lỗi mạng"), Map.entry("package_resolution", "Không tìm được gói phụ thuộc"),
            Map.entry("lockfile_mismatch", "Lockfile không khớp"), Map.entry("test_assertion", "Assertion thất bại"),
            Map.entry("test_timeout", "Test quá thời gian"), Map.entry("compiler_error", "Lỗi biên dịch"),
            Map.entry("bundle_error", "Lỗi đóng gói"), Map.entry("runtime_version", "Sai phiên bản runtime"),
            Map.entry("lint_violation", "Lỗi lint"), Map.entry("runner_failure", "Lỗi runner"),
            Map.entry("unclassified", "Chưa có mã nguyên nhân"));

    private final FailureStatistics statistics;
    private final TelegramClient telegram;
    private final String repo;
    private final long chatId;
    private final long reviewerId;

    TelegramFailureStatistics(FailureStatistics statistics, TelegramClient telegram,
                              @Value("${cfa.orchestrator.demo-repo}") String repo,
                              @Value("${cfa.telegram.chat-id:0}") long chatId,
                              @Value("${cfa.telegram.reviewer-id:0}") long reviewerId) {
        this.statistics = statistics;
        this.telegram = telegram;
        this.repo = repo;
        this.chatId = chatId;
        this.reviewerId = reviewerId;
    }

    void handle(TelegramClient.Update update) {
        if (update.chatId() != chatId || reviewerId <= 0 || update.reviewerId() != reviewerId) {
            return;
        }
        var command = COMMAND.matcher(update.messageText().strip());
        if (!command.matches()) {
            return;
        }
        String argument = command.group(1);
        if (argument != null && !argument.matches("(?:[1-9]|[1-8][0-9]|90)")) {
            telegram.sendAlert(chatId, "Dùng /failure_stats hoặc /failure_stats <số ngày từ 1 đến 90>.");
            return;
        }
        int days = argument == null ? 7 : Integer.parseInt(argument);
        telegram.sendAlert(chatId, report(days, OffsetDateTime.now(ZONE)));
    }

    String report(int days, OffsetDateTime until) {
        OffsetDateTime from = until.minusDays(days);
        var text = new StringBuilder("Thống kê lỗi CFA · ").append(repo).append('\n')
                .append(DATE.format(from)).append(" – ").append(DATE.format(until)).append(" (giờ Việt Nam)\n");
        var causes = statistics.topCauses(repo, from, until);
        if (causes.isEmpty()) {
            return text.append("\nChưa có lỗi được Analyzer phân loại trong kỳ.").toString();
        }
        for (var cause : causes) {
            text.append('\n').append("ci".equals(cause.stage()) ? "CI" : "Deploy").append(" · ")
                    .append(CAUSES.getOrDefault(cause.code(), cause.code())).append(" (").append(cause.code())
                    .append(") · ").append(cause.count()).append(" lượt");
            if (cause.auditId() != null) {
                text.append(" · Audit #").append(cause.auditId());
            }
            text.append("\nhttps://github.com/").append(repo).append("/actions/runs/").append(cause.runId())
                    .append("/attempts/").append(cause.attempt()).append('\n');
        }
        return text.toString().stripTrailing();
    }
}
