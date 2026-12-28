package com.aiassistant.project;

import com.aiassistant.config.OwnerIdentity;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.common.PageRequest;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static com.aiassistant.integrations.PublicApiHttp.failure;

@Service
public class ProjectService {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectService.class);
    private final OwnerIdentity owner;
    private final String repository;
    private final Duration interval;
    private final GitHubIssues github;
    private final ProjectStore store;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("github-project-sync").factory());

    ProjectService(OwnerIdentity owner, GitHubIssues github, ProjectStore store,
            @Value("${assistant.project.repository:}") String repository,
            @Value("${assistant.project.sync-interval:15m}") Duration interval) {
        this.owner = owner;
        this.github = github;
        this.store = store;
        this.repository = repository.strip();
        this.interval = interval;
        if (!this.repository.isEmpty() && (!GitHubIssues.validRepository(this.repository)
                || interval.compareTo(Duration.ofMinutes(5)) < 0 || interval.compareTo(Duration.ofDays(1)) > 0)) {
            throw new IllegalArgumentException("Expected owner/repo and a sync interval from 5m to 24h");
        }
    }

    public record Status(String repository, Instant lastAttemptAt, Instant lastSuccessAt, String lastError,
                         boolean syncing, int open, int closed, int proposed, int criteria, int dependencies, int missing,
                         boolean paused, int approved, int rejected) {}
    public record Entry(int number, int revision, String decision, Instant updatedAt, String url, JsonNode details) {}

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (repository.isEmpty()) return;
        owner.configuredOwner().ifPresent(id -> timer.scheduleWithFixedDelay(() -> {
            try {
                sync(id);
            } catch (RuntimeException e) {
                LOG.warn("Project synchronization skipped or failed ({})", e instanceof ContractException error
                        ? error.getError().getCode() : e.getClass().getSimpleName());
            }
        }, 0, interval.toSeconds(), TimeUnit.SECONDS));
    }

    @PreDestroy
    void stop() { timer.shutdownNow(); }

    public Status sync(UUID id) {
        check(id);
        refresh(store.begin(id, repository));
        return store.status(id, repository);
    }

    // Keep polling Telegram while a multi-page GitHub request is in flight.
    void requestSync(UUID id) {
        check(id);
        var lease = store.begin(id, repository);
        try {
            timer.execute(() -> {
                try {
                    refresh(lease);
                } catch (RuntimeException e) {
                    LOG.warn("Requested GitHub sync failed ({})", e.getClass().getSimpleName());
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            store.failed(lease, ErrorCode.INTERRUPTED);
            throw failure(ErrorCode.INTERRUPTED, "Project service stopping", true);
        }
    }

    private void refresh(ProjectStore.Lease lease) {
        GitHubIssues.Snapshot snapshot;
        try {
            snapshot = github.read(repository);
            store.publish(lease, snapshot);
        } catch (RuntimeException ex) {
            var code = ex instanceof ContractException error ? error.getError().getCode() : ErrorCode.INTERNAL_ERROR;
            store.failed(lease, code);
            if (code == ErrorCode.DEADLINE_EXCEEDED || code == ErrorCode.OUTPUT_LIMIT) {
                throw failure(ErrorCode.INTEGRATION_UNAVAILABLE, "GitHub snapshot incomplete", true);
            }
            throw ex;
        }
        LOG.info("GitHub project synchronized (issues={})", snapshot.issues().size());
    }

    public Status status(UUID id) {
        check(id);
        return store.status(id, repository);
    }

    public record Check(int number, int step, String criterion, String test, String expected) {}
    public record DiagramData(String title, String base, List<String> steps, List<Check> checks) {
        static DiagramData from(String title, String base, JsonNode plan, JsonNode criteria) {
            var steps = plan.path("steps").valueStream().map(JsonNode::asText).toList();
            var checks = plan.path("checks").valueStream().map(item -> {
                int n = item.path("n").asInt();
                return new Check(n, item.path("step").asInt(), criteria.path(n - 1).path("text").asText(),
                        item.path("test").asText(), item.path("expected").asText());
            }).toList();
            return new DiagramData(title, base, steps, checks);
        }
    }

    public record Artifacts(String markdown, String diagram, String review, String estimate, DiagramData graph) {}

    public Artifacts artifacts(UUID owner, int number) {
        return store.artifacts(owner, check(owner), number);
    }

    public String artifact(UUID owner, int number, boolean diagram) {
        var files = artifacts(owner, number);
        return files == null ? null : diagram ? files.diagram() : files.markdown();
    }

    public Page<Entry> issues(UUID id, PageRequest page) {
        check(id);
        return store.list(id, repository, null, page);
    }

    public Entry issue(UUID id, int number) {
        check(id);
        if (number < 1) throw new IllegalArgumentException("Expected a positive issue number");
        return store.list(id, repository, number, new PageRequest(0, 1)).getItems().stream().findFirst()
                .orElseThrow(() -> failure(ErrorCode.NOT_FOUND, "Issue not found in current backlog", false));
    }

    String check(UUID id) {
        if (owner.configuredOwner().filter(o -> o.equals(id)).isEmpty()) {
            throw failure(ErrorCode.ACCESS_DENIED, "Project unavailable to this owner", false);
        }
        if (repository.isEmpty()) throw failure(ErrorCode.NOT_FOUND, "Project not configured", false);
        return repository;
    }
}
