package com.aiassistant.integrations.calendar;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
class CalendarHttp {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_BYTES = 1024 * 1024;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json;

    CalendarHttp(ObjectMapper json) {
        this.json = json;
    }

    Response get(URI uri, String token, Instant deadline) {
        var request = HttpRequest.newBuilder(uri).GET();
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return send(request, deadline);
    }

    Response postForm(URI uri, String form, Instant deadline) {
        return send(HttpRequest.newBuilder(uri).header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form)), deadline);
    }

    private Response send(HttpRequest.Builder request, Instant deadline) {
        Duration remaining = Duration.between(Instant.now(), deadline);
        if (remaining.isNegative() || remaining.isZero()) {
            throw deadline();
        }
        Duration timeout = remaining.compareTo(REQUEST_TIMEOUT) < 0 ? remaining : REQUEST_TIMEOUT;
        var result = http.sendAsync(request.timeout(timeout).header("Accept", "application/json").build(),
            info -> new LimitedBody());
        try {
            var response = result.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            var body = response.statusCode() == 200 ? json.readTree(response.body()) : null;
            return new Response(response.statusCode(), body);
        } catch (InterruptedException e) {
            result.cancel(true);
            Thread.currentThread().interrupt();
            throw new ContractException(new ErrorInfo(ErrorCode.INTERRUPTED, "Calendar request interrupted", false));
        } catch (TimeoutException | ExecutionException e) {
            result.cancel(true);
            if (!Instant.now().isBefore(deadline)) {
                throw deadline();
            }
            throw unavailable("Calendar request did not complete", true);
        } catch (IOException e) {
            throw unavailable("Calendar provider returned invalid JSON", false);
        }
    }

    static ContractException unavailable(String message, boolean retryable) {
        return new ContractException(new ErrorInfo(ErrorCode.INTEGRATION_UNAVAILABLE, message, retryable));
    }

    private static ContractException deadline() {
        return new ContractException(new ErrorInfo(ErrorCode.DEADLINE_EXCEEDED, "Task deadline exceeded", false));
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    record Response(int status, JsonNode body) {
        JsonNode requiredBody(String errorMessage) {
            if (status != 200 || body == null || !body.isObject()) {
                throw unavailable(errorMessage, status == 429 || status >= 500);
            }
            return body;
        }
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> downstream = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private long bytes;

        @Override public CompletionStage<byte[]> getBody() { return downstream.getBody(); }
        @Override public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            downstream.onSubscribe(value);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                bytes += buffer.remaining();
            }
            if (bytes > MAX_BYTES) {
                subscription.cancel();
                downstream.onError(new IOException("Calendar response is too large"));
            } else {
                downstream.onNext(buffers);
            }
        }
        @Override public void onError(Throwable error) { downstream.onError(error); }
        @Override public void onComplete() { downstream.onComplete(); }
    }
}
