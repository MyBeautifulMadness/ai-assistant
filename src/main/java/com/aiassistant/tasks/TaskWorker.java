package com.aiassistant.tasks;

import com.aiassistant.contracts.agent.Agent;
import com.aiassistant.contracts.agent.AgentResult;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.task.ClaimedTask;
import com.aiassistant.contracts.task.Channel;
import com.aiassistant.contracts.task.TaskService;
import com.aiassistant.observability.TaskTelemetry;
import com.aiassistant.project.ProjectAnalysis;
import io.opentelemetry.api.trace.SpanKind;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;

@Component
@ConditionalOnProperty(name = "assistant.task.worker.enabled", havingValue = "true")
class TaskWorker {
    private static final long WORKER_LOCK = 1409694611L;
    private static final Logger LOG = LoggerFactory.getLogger(TaskWorker.class);
    private final DataSource dataSource;
    private final TaskService tasks;
    private final Agent agent;
    private final ProjectAnalysis project;
    private final TaskTelemetry telemetry;
    private final Thread worker = Thread.ofVirtual().name("task-worker").unstarted(this::run);
    private volatile boolean stopping;

    TaskWorker(DataSource dataSource, TaskService tasks, Agent agent, TaskTelemetry telemetry, ProjectAnalysis project) {
        this.project = project;
        this.dataSource = dataSource;
        this.tasks = tasks;
        this.agent = agent;
        this.telemetry = telemetry;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        worker.start();
    }

    @PreDestroy
    void stop() throws InterruptedException {
        stopping = true;
        worker.interrupt();
        worker.join();
    }

    private void run() {
        while (!stopping) {
            try (Connection lease = dataSource.getConnection()) {
                if (lock(lease, "SELECT pg_try_advisory_lock(?)")) {
                    try {
                        drain(lease);
                    } finally {
                        release(lease);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (SQLException | RuntimeException e) {
                if (!stopping) {
                    LOG.warn("Task worker paused after {}", e.getClass().getSimpleName());
                }
            }
            try {
                if (!stopping) {
                    Thread.sleep(1000);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void drain(Connection lease) throws SQLException, InterruptedException {
        if (stopping) {
            return;
        }
        int recovered = tasks.recoverInterrupted();
        if (recovered > 0) {
            LOG.info("Marked {} interrupted tasks as failed", recovered);
        }
        while (!stopping && !Thread.currentThread().isInterrupted()) {
            if (!lease.isValid(2)) {
                throw new SQLException("Lost task worker lease");
            }
            var claimed = tasks.claimNext();
            if (claimed.isPresent()) {
                execute(claimed.get());
            } else {
                Thread.sleep(350);
            }
        }
    }

    private void execute(ClaimedTask claimed) {
        var context = claimed.getRequest().getContext();
        try (var task = MDC.putCloseable("taskId", context.getTaskId().toString());
                var trace = MDC.putCloseable("traceId", context.getTraceId());
                var operation = telemetry.start("task.execute", SpanKind.INTERNAL, context)) {
            operation.field("task_source", claimed.getSource().name());
            AgentResult result = null;
            ProjectAnalysis.Outcome analysis = null;
            ErrorInfo error = null;
            try {
                if (!stopping) {
                    analysis = project.runIfLinked(context).orElse(null);
                    result = analysis == null ? agent.run(claimed.getRequest()) : analysis.result();
                }
            } catch (ContractException exception) {
                error = exception.getError();
            } catch (org.springframework.dao.DataAccessResourceFailureException unavailable) {
                // Reacquire the worker lease before recovering durable checkpoints after a DB disconnect.
                throw unavailable;
            } catch (RuntimeException exception) {
                LOG.warn("Agent failed with {}", exception.getClass().getSimpleName());
                error = new ErrorInfo(ErrorCode.INTERNAL_ERROR, "Agent execution failed", false);
            }
            boolean interrupted = Thread.interrupted();
            try {
                if (interrupted || stopping) {
                    error = new ErrorInfo(ErrorCode.INTERRUPTED, "Worker stopped during task execution", false);
                } else if (error == null && !Instant.now().isBefore(context.getDeadline())) {
                    error = new ErrorInfo(ErrorCode.DEADLINE_EXCEEDED, "Task deadline exceeded", false);
                } else if (error == null && (result == null || result.getIterations() <= 0)) {
                    error = new ErrorInfo(ErrorCode.INTERNAL_ERROR, "Agent returned an invalid result", false);
                }
                if (error == null) {
                    if (analysis == null) tasks.succeed(context.getTaskId(), result);
                    else project.finish(context.getTaskId(), analysis);
                    operation.field("chat_iterations", result.getIterations());
                    operation.success();
                } else {
                    boolean background = claimed.getSource() == Channel.BACKGROUND;
                    if (background && tasks.deferBackground(context.getTaskId(), error)) {
                        operation.field("deferred", "true");
                    } else {
                        tasks.fail(context.getTaskId(), error);
                    }
                    operation.failure(error.getCode());
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static boolean lock(Connection connection, String sql) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            statement.setLong(1, WORKER_LOCK);
            try (var result = statement.executeQuery()) {
                return result.next() && result.getBoolean(1);
            }
        }
    }

    private static void release(Connection connection) throws SQLException {
        boolean interrupted = Thread.interrupted();
        try {
            lock(connection, "SELECT pg_advisory_unlock(?)");
        } catch (SQLException e) {
            connection.abort(Runnable::run);
            throw e;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
