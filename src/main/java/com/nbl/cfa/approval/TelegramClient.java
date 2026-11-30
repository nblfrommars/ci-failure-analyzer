package com.nbl.cfa.approval;

import java.util.List;
import java.util.UUID;

public interface TelegramClient {
    void sendApproval(long chatId, String text, UUID approvalId);

    List<Update> getUpdates(long offset);

    void answerCallback(String callbackId, String text);

    record Update(long updateId, String callbackId, long chatId, long reviewerId, String data) {
    }
}
