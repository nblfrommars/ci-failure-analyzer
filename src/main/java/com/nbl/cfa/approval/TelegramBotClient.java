package com.nbl.cfa.approval;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "cfa.telegram.enabled", havingValue = "true")
public class TelegramBotClient implements TelegramClient {

    private final String botToken;
    private final JsonMapper jsonMapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public TelegramBotClient(@Value("${cfa.telegram.bot-token:}") String botToken, JsonMapper jsonMapper) {
        if (!botToken.matches("[0-9]+:[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Cần TELEGRAM_BOT_TOKEN hợp lệ khi bật Telegram approval");
        }
        this.botToken = botToken;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void sendApproval(long chatId, String text, UUID approvalId) {
        post("sendMessage", Map.of("chat_id", chatId, "text", text, "reply_markup", Map.of(
                "inline_keyboard", List.of(List.of(
                        Map.of("text", "Duyệt", "callback_data", "approve:" + approvalId),
                        Map.of("text", "Từ chối", "callback_data", "reject:" + approvalId))))));
    }

    @Override
    public long sendAlert(long chatId, String text) {
        long messageId = post("sendMessage", Map.of("chat_id", chatId, "text", text,
                "link_preview_options", Map.of("is_disabled", true))).path("message_id").asLong(0);
        if (messageId <= 0) {
            throw new IllegalStateException("Telegram không xác nhận mã tin nhắn cảnh báo");
        }
        return messageId;
    }

    @Override
    public List<Update> getUpdates(long offset) {
        JsonNode result = post("getUpdates", Map.of("offset", offset, "timeout", 5,
                "allowed_updates", List.of("callback_query", "message")));
        List<Update> updates = new ArrayList<>();
        for (JsonNode item : result) {
            JsonNode callback = item.path("callback_query");
            if (callback.isObject()) {
                updates.add(new Update(item.path("update_id").asLong(), callback.path("id").asText(""),
                        callback.path("message").path("chat").path("id").asLong(),
                        callback.path("from").path("id").asLong(), callback.path("data").asText("")));
            } else {
                JsonNode message = item.path("message");
                updates.add(new Update(item.path("update_id").asLong(), "",
                        message.path("chat").path("id").asLong(), message.path("from").path("id").asLong(),
                        "", message.path("text").asText("")));
            }
        }
        return updates;
    }

    @Override
    public void answerCallback(String callbackId, String text) {
        post("answerCallbackQuery", Map.of("callback_query_id", callbackId, "text", text));
    }

    private JsonNode post(String method, Map<String, ?> payload) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.telegram.org/bot" + botToken + "/" + method))
                .header("Content-Type", "application/json").timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(payload))).build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("Telegram " + method + " trả HTTP " + response.statusCode());
            }
            JsonNode body;
            try {
                body = jsonMapper.readTree(response.body());
            } catch (RuntimeException e) {
                throw new IllegalStateException("Telegram " + method + " trả JSON không hợp lệ");
            }
            if (body == null || !body.path("ok").asBoolean(false)) {
                throw new IllegalStateException("Telegram " + method + " không xác nhận thành công");
            }
            return body.path("result");
        } catch (IOException e) {
            throw new IllegalStateException("Không kết nối được Telegram " + method);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Lời gọi Telegram " + method + " bị gián đoạn");
        }
    }
}
