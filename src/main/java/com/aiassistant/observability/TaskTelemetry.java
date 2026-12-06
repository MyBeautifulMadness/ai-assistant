package com.aiassistant.observability;

import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.IdGenerator;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static io.opentelemetry.api.common.AttributeKey.stringKey;

@Component
public final class TaskTelemetry {
    private static final Logger LOG = LoggerFactory.getLogger(TaskTelemetry.class);
    private static final IdGenerator RANDOM_IDS = IdGenerator.random();
    private static final TaskTelemetry LOCAL = new TaskTelemetry("");

    private final ThreadLocal<String> rootTraceId = new ThreadLocal<>();
    private final SdkTracerProvider provider;
    private final Tracer tracer;

    public TaskTelemetry(@Value("${assistant.telemetry.traces-endpoint:}") String endpoint) {
        var builder = SdkTracerProvider.builder()
                .setResource(Resource.getDefault().toBuilder().put(stringKey("service.name"), "ai-assistant").build())
                // Continue using the trace ID assigned by the queue, including after a worker restart.
                .setIdGenerator(new IdGenerator() {
                    @Override
                    public String generateSpanId() {
                        return RANDOM_IDS.generateSpanId();
                    }

                    @Override
                    public String generateTraceId() {
                        String assigned = rootTraceId.get();
                        return assigned == null ? RANDOM_IDS.generateTraceId() : assigned;
                    }
                });
        if (!endpoint.isBlank()) {
            var exporter = OtlpHttpSpanExporter.builder().setEndpoint(endpoint)
                    .setTimeout(Duration.ofSeconds(3)).build();
            builder.addSpanProcessor(BatchSpanProcessor.builder(exporter).build());
        }
        provider = builder.build();
        tracer = provider.get("com.aiassistant");
    }

    public static TaskTelemetry local() {
        return LOCAL;
    }

    public Operation start(String name, SpanKind kind, ExecutionContext execution) {
        var builder = tracer.spanBuilder(name).setSpanKind(kind);
        Span span;
        if (execution.getTraceId().equals(Span.current().getSpanContext().getTraceId())) {
            span = builder.startSpan();
        } else {
            rootTraceId.set(execution.getTraceId());
            try {
                span = builder.setNoParent().startSpan();
            } finally {
                rootTraceId.remove();
            }
        }
        return new Operation(name, span, execution);
    }

    @PreDestroy
    void shutdown() {
        provider.close();
    }

    public static final class Operation implements AutoCloseable {
        private final String name;
        private final Span span;
        private final Scope scope;
        private final long started = System.nanoTime();
        private final Map<String, Object> fields = new LinkedHashMap<>();
        private ErrorCode error = ErrorCode.INTERNAL_ERROR;

        private Operation(String name, Span span, ExecutionContext execution) {
            this.name = name;
            this.span = span;
            scope = span.makeCurrent();
            field("task_id", execution.getTaskId().toString());
            fields.put("trace_id", span.getSpanContext().getTraceId());
            fields.put("span_id", span.getSpanContext().getSpanId());
        }

        public void field(String key, String value) {
            span.setAttribute(key, value);
            fields.put(key, value);
        }

        public void field(String key, long value) {
            span.setAttribute(key, value);
            fields.put(key, value);
        }

        public void field(String key, double value) {
            span.setAttribute(key, value);
            fields.put(key, value);
        }

        public void success() {
            error = null;
        }

        public void failure(ErrorCode code) {
            error = code;
        }

        @Override
        public void close() {
            var log = LOG.atInfo().addKeyValue("event", name)
                    .addKeyValue("duration_ms", (System.nanoTime() - started) / 1_000_000)
                    .addKeyValue("outcome", error == null ? "success" : "error");
            if (error == null) {
                span.setStatus(StatusCode.OK);
            } else {
                span.setStatus(StatusCode.ERROR, error.name());
                log.addKeyValue("error_code", error.name());
            }
            fields.forEach(log::addKeyValue);
            try {
                log.log("Operation finished");
            } finally {
                scope.close();
                span.end();
            }
        }
    }
}
