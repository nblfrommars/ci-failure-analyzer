package com.nbl.cfa.approval;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "cfa.telegram.enabled", havingValue = "true")
class TelegramApprovalWorker {

    private static final Logger log = LoggerFactory.getLogger(TelegramApprovalWorker.class);
    private final TelegramApprovalService service;
    private final TelegramClient telegram;
    private final TelegramAlertService alerts;
    private final TelegramFailureStatistics statistics;
    private long offset;

    TelegramApprovalWorker(TelegramApprovalService service, TelegramClient telegram, TelegramAlertService alerts,
                           TelegramFailureStatistics statistics) {
        this.service = service;
        this.telegram = telegram;
        this.alerts = alerts;
        this.statistics = statistics;
    }

    @Scheduled(fixedDelay = 2000)
    void poll() {
        service.expirePending();
        try {
            service.sendPendingRequest();
        } catch (IllegalStateException e) {
            log.warn("Gửi yêu cầu duyệt Telegram thất bại: {}", e.getMessage());
        }
        try {
            for (TelegramClient.Update update : telegram.getUpdates(offset)) {
                if (!update.callbackId().isBlank()) {
                    String feedback = service.handle(update);
                    try {
                        telegram.answerCallback(update.callbackId(), feedback);
                    } catch (IllegalStateException e) {
                        log.warn("Telegram chưa xác nhận phản hồi nút duyệt: {}", e.getMessage());
                    }
                } else {
                    statistics.handle(update);
                }
                offset = Math.max(offset, update.updateId() + 1);
            }
        } catch (IllegalStateException e) {
            log.warn("Đọc hoặc xử lý cập nhật Telegram thất bại: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 2000)
    void notifyFailures() {
        try {
            alerts.sendPending();
        } catch (IllegalStateException e) {
            log.warn("Gửi cảnh báo Telegram thất bại: {}", e.getMessage());
        }
    }
}
