package com.aiassistant.interfaces.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

@Component
@ConditionalOnProperty(name = "assistant.telegram.enabled", havingValue = "true")
public class TelegramClient {
    private static final int MESSAGE_SIZE = 3900;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json;
    private final URI base;
    private final AtomicReference<Instant> sendAfter = new AtomicReference<>(Instant.MIN);

    @Autowired
    TelegramClient(ObjectMapper json, @Value("${assistant.telegram.token:}") String token) {
        this(json, endpoint(token));
    }

    TelegramClient(ObjectMapper json, URI base) {
        this.json = json;
        this.base = base;
    }

    private static URI endpoint(String token) {
        if (!token.matches("[0-9]+:[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("TELEGRAM_BOT_TOKEN must be configured for Telegram");
        }
        return URI.create("https://api.telegram.org/bot" + token + "/");
    }

    public boolean reachable() {
        try {
            return call("getMe", json.createObjectNode()).path("is_bot").asBoolean();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Failure unavailable) {
            return false;
        }
    }

    JsonNode updates(Long offset, boolean pending) throws Failure, InterruptedException {
        var args = json.createObjectNode().put("timeout", pending ? 1 : 10).put("limit", 25);
        args.putArray("allowed_updates").add("message");
        if (offset != null) {
            args.put("offset", offset);
        }
        JsonNode result = call("getUpdates", args);
        if (!result.isArray()) {
            throw new Failure(2);
        }
        return result;
    }

    long sendWaiting(long chat) throws Failure, InterruptedException {
        return post(chat, null, "Жду ответ…").path("message_id").asLong();
    }

    void send(long chat, String text) throws Failure, InterruptedException {
        deliver(chat, null, text);
    }

    void deliver(long chat, Long waitingMessage, String text) throws Failure, InterruptedException {
        for (int start = 0; start < text.length();) {
            int end = Math.min(start + MESSAGE_SIZE, text.length());
            if (end < text.length()) {
                // Keep a report's model or task block together when it fits in the next message.
                int boundary = text.lastIndexOf("\n\n", end - 2);
                if (boundary >= start + MESSAGE_SIZE / 2) {
                    end = boundary + 2;
                } else if (Character.isHighSurrogate(text.charAt(end - 1))) {
                    end--;
                }
            }
            String part = text.substring(start, end);
            if (!part.isBlank()) {
                post(chat, waitingMessage, part);
                waitingMessage = null;
            }
            start = end;
        }
    }

    public record ChannelPost(String state, String receipt, long delay) {}

    /** A public report can only target a verified channel. No fallback to a user or group. */
    public ChannelPost postDevlog(String channel,String text) throws InterruptedException {
        if (!channel.matches("@[A-Za-z][A-Za-z0-9_]{3,31}|-100[0-9]{5,16}") || text.length()>MESSAGE_SIZE)
            return new ChannelPost("BLOCKED",null,0);
        boolean sending=false;
        try {
            var chat=call("getChat",json.createObjectNode().put("chat_id",channel));
            long id=chat.path("id").asLong();
            if (!"channel".equals(chat.path("type").asText()) || id>=0
                    || !(channel.equals(String.valueOf(id)) || channel.equalsIgnoreCase("@"+chat.path("username").asText())))
                return new ChannelPost("BLOCKED",null,0);
            var me=call("getMe",json.createObjectNode());
            var role=call("getChatMember",json.createObjectNode().put("chat_id",id).put("user_id",me.path("id").asLong()));
            if (!role.path("can_post_messages").asBoolean()) return new ChannelPost("RETRY",null,300);
            var args=json.createObjectNode().put("chat_id",id).put("text",text);
            args.putObject("link_preview_options").put("is_disabled",true);
            sending=true;
            long message=call("sendMessage",args).path("message_id").asLong();
            return message>0 ? new ChannelPost("SENT",String.valueOf(message),0)
                    : new ChannelPost("UNCERTAIN",null,0);
        } catch(Failure e) {
            if (!sending || e.rateLimited()) return new ChannelPost("RETRY",null,Math.max(120,e.retrySeconds()));
            return new ChannelPost(e.retryable()?"UNCERTAIN":"BLOCKED",null,0);
        }
    }

    private JsonNode post(long chat, Long messageId, String text) throws Failure, InterruptedException {
        Instant now = Instant.now();
        if (now.isBefore(sendAfter.get())) {
            throw new Failure(Math.max(2, Duration.between(now, sendAfter.get()).toSeconds() + 1), true, true);
        }
        var args = json.createObjectNode().put("chat_id", chat).put("text", text);
        try {
            if (messageId != null) {
                try {
                    return call("editMessageText", args.put("message_id", messageId));
                } catch (Failure e) {
                    if (e.retryable()) throw e;
                    // The user may have deleted the placeholder before the answer arrived.
                    args.remove("message_id");
                }
            }
            return call("sendMessage", args);
        } catch (Failure e) {
            if (e.rateLimited()) {
                Instant until = Instant.now().plusSeconds(e.retrySeconds());
                sendAfter.accumulateAndGet(until, (previous, next) -> previous.isAfter(next) ? previous : next);
            }
            throw e;
        }
    }

    private JsonNode call(String method, JsonNode args) throws Failure, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(base.resolve(method)).timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(args.toString())).build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            var body = json.readTree(response.body());
            if (body != null && response.statusCode() == 200 && body.path("ok").asBoolean()) {
                return body.path("result");
            }
            long retry = body == null ? 2 : body.path("parameters").path("retry_after").asLong(2);
            int status = body == null ? response.statusCode() : body.path("error_code").asInt(response.statusCode());
            // A retry can reach Telegram after the previous edit already succeeded.
            if (method.equals("editMessageText") && status == 400 && body != null
                    && body.path("description").asText().contains("message is not modified")) {
                return body;
            }
            boolean retryable = status < 400 || status == 408 || status == 429 || status >= 500;
            throw new Failure(Math.clamp(retry, 2, 3600), retryable, status == 429);
        } catch (IOException e) {
            // The request URL contains the bot token. Keep it out of logs and exceptions.
            throw new Failure(2);
        }
    }

    static final class Failure extends Exception {
        private final long retrySeconds;
        private final boolean retryable;
        private final boolean rateLimited;

        Failure(long retrySeconds) {
            this(retrySeconds, true, false);
        }

        Failure(long retrySeconds, boolean retryable, boolean rateLimited) {
            super("Telegram request failed");
            this.retrySeconds = retrySeconds;
            this.retryable = retryable;
            this.rateLimited = rateLimited;
        }

        long retrySeconds() { return retrySeconds; }
        boolean retryable() { return retryable; }
        boolean rateLimited() { return rateLimited; }
    }
}
