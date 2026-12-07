package com.aiassistant.integrations;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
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
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public class PublicApiHttp {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectReader reader;

    public PublicApiHttp(ObjectMapper mapper) {
        reader = mapper.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public JsonNode get(URI uri, Map<String, String> headers, Instant deadline) {
        return send(HttpRequest.newBuilder(uri).GET(), headers, deadline);
    }

    public JsonNode postJson(URI uri, Map<String, String> headers, JsonNode body, Instant deadline) {
        return send(HttpRequest.newBuilder(uri).version(HttpClient.Version.HTTP_1_1)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())), headers, deadline);
    }

    private JsonNode send(HttpRequest.Builder request, Map<String, String> headers, Instant deadline) {
        Duration remaining = Duration.between(Instant.now(), deadline);
        if (remaining.isNegative() || remaining.isZero()) {
            throw deadlineExceeded();
        }
        Duration timeout = remaining.compareTo(REQUEST_TIMEOUT) < 0 ? remaining : REQUEST_TIMEOUT;
        request.timeout(timeout);
        headers.forEach(request::header);
        var pending = client.sendAsync(request.build(), info -> info.statusCode() == 200
                ? new LimitedBody() : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            var response = pending.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            int status = response.statusCode();
            if (status == 429 || status == 403 && (response.headers().firstValue("Retry-After").isPresent()
                    || response.headers().firstValue("X-RateLimit-Remaining").filter("0"::equals).isPresent())) {
                throw failure(ErrorCode.RATE_LIMITED, "Provider rate limit reached", true);
            }
            if (status == 404) {
                throw failure(ErrorCode.NOT_FOUND, "Provider resource not found", false);
            }
            if (status != 200) {
                throw failure(ErrorCode.INTEGRATION_UNAVAILABLE, "Provider rejected the request", status >= 500);
            }
            return reader.readValue(response.body());
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw failure(ErrorCode.INTERRUPTED, "Provider request interrupted", false);
        } catch (ExecutionException | TimeoutException e) {
            pending.cancel(true);
            if (!Instant.now().isBefore(deadline)) {
                throw deadlineExceeded();
            }
            if (e.getCause() instanceof ResponseTooLarge) {
                throw failure(ErrorCode.OUTPUT_LIMIT, "Provider response is too large", false);
            }
            throw failure(ErrorCode.INTEGRATION_UNAVAILABLE, "Provider request did not complete", true);
        } catch (IOException e) {
            throw invalidResponse();
        }
    }

    public static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    public static ContractException invalidResponse() {
        return failure(ErrorCode.INTEGRATION_UNAVAILABLE, "Provider returned an invalid response", false);
    }

    public static ContractException failure(ErrorCode code, String message, boolean retryable) {
        return new ContractException(new ErrorInfo(code, message, retryable));
    }

    private static ContractException deadlineExceeded() {
        return failure(ErrorCode.DEADLINE_EXCEEDED, "Task deadline exceeded", false);
    }

    private static final class ResponseTooLarge extends IOException {}

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> downstream = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private long bytes;

        @Override public CompletionStage<byte[]> getBody() { return downstream.getBody(); }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            downstream.onSubscribe(value);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                bytes += buffer.remaining();
            }
            if (bytes > MAX_RESPONSE_BYTES) {
                subscription.cancel();
                downstream.onError(new ResponseTooLarge());
            } else {
                downstream.onNext(buffers);
            }
        }

        @Override public void onError(Throwable error) { downstream.onError(error); }
        @Override public void onComplete() { downstream.onComplete(); }
    }
}
