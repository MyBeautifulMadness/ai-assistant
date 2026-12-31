package com.aiassistant.interfaces.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TelegramClientTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ConcurrentLinkedQueue<String> errors = new ConcurrentLinkedQueue<>();
    private final CopyOnWriteArrayList<String> methods = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<JsonNode> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private TelegramClient client;
    private String chatType="channel";
    private boolean allowPosts=true;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/bot/", exchange -> {
            try (exchange) {
                methods.add(exchange.getRequestURI().getPath().substring("/bot/".length()));
                requests.add(json.readTree(exchange.getRequestBody()));
                var error = errors.poll();
                var body = json.createObjectNode().put("ok", error == null);
                int status = error == null ? 200 : error.equals("busy") ? 429 : 400;
                if (error == null) {
                    var result=body.putObject("result");
                    switch(methods.getLast()) {
                        case "getChat" -> result.put("type",chatType).put("id",-100123456789L).put("username","testchannel");
                        case "getMe" -> result.put("id",42).put("is_bot",true);
                        case "getChatMember" -> result.put("can_post_messages",allowPosts);
                        default -> result.put("message_id",51);
                    }
                }
                else body.put("error_code", status).put("description", error);
                byte[] bytes = json.writeValueAsBytes(body);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        client = new TelegramClient(json, URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/bot/"));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void channelPublishingRequiresTheConfiguredChannelAndPermission() throws Exception {
        assertThat(client.postDevlog("42","text").state()).isEqualTo("BLOCKED");
        assertThat(methods).isEmpty();
        chatType="supergroup";
        assertThat(client.postDevlog("@testchannel","text").state()).isEqualTo("BLOCKED");
        chatType="channel";
        assertThat(client.postDevlog("@otherchannel","text").state()).isEqualTo("BLOCKED");
        allowPosts=false;
        assertThat(client.postDevlog("@testchannel","text").state()).isEqualTo("RETRY");
        assertThat(methods).doesNotContain("sendMessage");
        allowPosts=true;
        var result=client.postDevlog("-100123456789","Дневник");
        assertThat(result.state()).isEqualTo("SENT");
        assertThat(result.receipt()).isEqualTo("51");
        assertThat(methods).containsOnlyOnce("sendMessage");
        assertThat(requests.getLast().path("chat_id").asLong()).isEqualTo(-100123456789L);
    }

    @Test
    void replacesWaitingMessageAndSendsOnlyTheRemainderSeparately() throws Exception {
        long id = client.sendWaiting(42);
        assertThat(id).isEqualTo(51);
        String answer = "а".repeat(3899) + "🙂 Конец";
        client.deliver(42, id, answer);
        assertThat(methods).containsExactly("sendMessage", "editMessageText", "sendMessage");
        assertThat(requests.getFirst().path("text").asText()).isEqualTo("Жду ответ…");
        assertThat(requests.get(1).path("message_id").asLong()).isEqualTo(id);
        assertThat(requests.get(1).path("chat_id").asLong()).isEqualTo(42);
        assertThat(requests.getLast().has("message_id")).isFalse();
        assertThat(requests.get(1).path("text").asText() + requests.getLast().path("text").asText()).isEqualTo(answer);
    }

    @Test
    void splitsLongReportsBetweenBlocksWithoutDroppingText() throws Exception {
        String first = "Модель · Astra\n" + "а".repeat(3000) + "\n\n";
        String second = "Модель · Sol\n" + "б".repeat(1200);
        client.send(42, first + second);
        assertThat(requests).extracting(r -> r.path("text").asText()).containsExactly(first, second);
    }

    @Test
    void sendsAnswerSeparatelyIfWaitingMessageWasDeleted() throws Exception {
        errors.add("Bad Request: message to edit not found");
        client.deliver(42, 51L, "Ответ");
        assertThat(methods).containsExactly("editMessageText", "sendMessage");
        assertThat(requests.getLast().has("message_id")).isFalse();
        assertThat(requests.getLast().path("text").asText()).isEqualTo("Ответ");
    }

    @Test
    void avoidsDuplicateAnswersOnRetriedEditAndRateLimit() throws Exception {
        errors.add("Bad Request: message is not modified");
        client.deliver(42, 51L, "Ответ");
        errors.add("busy");
        assertThatThrownBy(() -> client.deliver(42, 52L, "Другой ответ")).isInstanceOf(TelegramClient.Failure.class);
        assertThat(methods).containsExactly("editMessageText", "editMessageText");
    }
}
