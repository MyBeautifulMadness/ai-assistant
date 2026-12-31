package com.aiassistant.project;

import com.aiassistant.budget.PlanRouting;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.common.PageRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

import static com.aiassistant.integrations.PublicApiHttp.failure;

@Component
class ProjectStore {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    ProjectStore(JdbcTemplate db, PlatformTransactionManager transactions, ObjectMapper json) {
        this.db = db;
        this.tx = new TransactionTemplate(transactions);
        this.json = json;
    }

    record Lease(UUID project, UUID token) {}
    private record Previous(long id, int revision, boolean present, Instant updated, JsonNode content) {}

    // A fenced lease avoids keeping a PostgreSQL connection open during HTTP calls.
    Lease begin(UUID owner, String repository) {
        return tx.execute(status -> {
            db.update("INSERT INTO github_projects(owner_id,repository) VALUES (?,?) ON CONFLICT DO NOTHING",
                    owner, repository);
            UUID token = UUID.randomUUID();
            var projects = db.query("""
                    UPDATE github_projects SET sync_token=?, lease_until=now()+interval '2 minutes',
                        last_attempt_at=now(), last_error=NULL
                    WHERE owner_id=? AND lower(repository)=lower(?) AND (lease_until IS NULL OR lease_until<=now())
                      AND (last_error IS DISTINCT FROM 'RATE_LIMITED' OR last_attempt_at<=now()-interval '1 hour')
                    RETURNING id
                    """, (rs, i) -> rs.getObject(1, UUID.class), token, owner, repository);
            if (projects.isEmpty()) {
                boolean limited = Boolean.TRUE.equals(db.queryForObject("""
                        SELECT last_error='RATE_LIMITED' FROM github_projects WHERE owner_id=? AND lower(repository)=lower(?)
                        """, Boolean.class, owner, repository));
                if (limited) throw failure(ErrorCode.RATE_LIMITED, "GitHub sync is cooling down", true);
                throw failure(ErrorCode.CONFLICT, "Project sync already running", true);
            }
            return new Lease(projects.getFirst(), token);
        });
    }

    void failed(Lease lease, ErrorCode error) {
        db.update("""
                UPDATE github_projects SET last_error=?, sync_token=NULL, lease_until=NULL
                WHERE id=? AND sync_token=?
                """, error.name(), lease.project(), lease.token());
    }

    void publish(Lease lease, GitHubIssues.Snapshot snapshot) {
        tx.executeWithoutResult(status -> {
            UUID project = lease.project();
            int locked = db.update("""
                    UPDATE github_projects SET github_id=?, last_success_at=now(), last_error=NULL,
                        sync_token=NULL, lease_until=NULL
                    WHERE id=? AND sync_token=? AND lease_until>now() AND (github_id IS NULL OR github_id=?)
                    """, snapshot.repositoryId(), project, lease.token(), snapshot.repositoryId());
            if (locked != 1) throw failure(ErrorCode.CONFLICT, "Sync expired or repository identity changed", false);
            var prior = new TreeMap<Integer, Previous>();
            db.query("""
                    SELECT i.number, i.github_id, i.revision, i.present, i.github_updated_at, v.content
                    FROM project_issues i JOIN project_issue_versions v USING(project_id, number, revision)
                    WHERE project_id=?
                    """, rs -> {
                prior.put(rs.getInt(1), new Previous(rs.getLong(2), rs.getInt(3), rs.getBoolean(4),
                        rs.getTimestamp(5).toInstant(), parse(rs.getString(6))));
            }, project);
            for (var item : snapshot.issues()) {
                var old = prior.remove(item.number());
                if (old != null && (old.id() != item.id() || item.updatedAt().isBefore(old.updated()))) {
                    throw failure(ErrorCode.CONFLICT, "Issue identity changed or GitHub snapshot is stale", true);
                }
                boolean changed = old == null || !old.present() || !item.content().equals(old.content());
                if (!changed && item.updatedAt().equals(old.updated())) continue;
                int revision = old == null ? 1 : old.revision() + (changed ? 1 : 0);
                db.update("""
                        INSERT INTO project_issues(project_id,number,github_id,revision,present,github_updated_at)
                        VALUES (?,?,?,?,true,?)
                        ON CONFLICT (project_id,number) DO UPDATE SET revision=excluded.revision, present=true,
                            github_updated_at=excluded.github_updated_at
                        """, project, item.number(), item.id(), revision, Timestamp.from(item.updatedAt()));
                if (changed) {
                    db.update("""
                            INSERT INTO project_issue_versions(project_id,number,revision,content) VALUES (?,?,?,?::jsonb)
                            """, project, item.number(), revision, item.content().toString());
                }
            }
            prior.forEach((number, old) -> {
                if (old.present()) db.update("UPDATE project_issues SET present=false WHERE project_id=? AND number=?",
                        project, number);
            });
            confirmIdeas(project);
        });
    }

    // Only the confirmed POST receipt can transfer consent. Never trust a marker, label or Issue text alone.
    private void confirmIdeas(UUID project) {
        db.update("""
                WITH matches AS (
                    SELECT i.id,b.number,b.revision,i.state,b.decision FROM project_ideas i
                    JOIN github_projects p ON p.id=i.project_id
                    JOIN project_backlog b ON b.project_id=i.project_id AND b.github_id=i.github_id
                       AND b.number=i.issue_number
                    WHERE p.id=? AND NOT p.paused AND i.state IN ('SENT','HOLD') AND p.last_attempt_at>=i.sent_at
                      AND b.content->>'state'='open'
                      AND b.content->>'title'=i.draft->>'title'
                      AND b.content->>'body'=i.issue_body AND b.content->'blockedBy'=i.draft->'blockedBy'
                      AND b.content->'labels'='[]'::jsonb AND NOT jsonb_exists(b.content,'milestone')
                      AND NOT EXISTS (SELECT 1 FROM project_dependencies d JOIN project_backlog dep
                          ON dep.project_id=d.project_id AND dep.number=d.blocked_by
                          WHERE d.project_id=p.id AND d.number=b.number AND dep.decision='REJECTED')
                ), approved AS (
                    UPDATE project_issue_versions v SET decision='APPROVED',decision_version=decision_version+1
                    FROM matches c WHERE v.project_id=? AND v.number=c.number AND v.revision=c.revision
                      AND c.state='SENT' AND c.decision='PROPOSED' AND v.decision_version=0 RETURNING c.id
                ), linked AS (
                    SELECT id FROM approved
                    UNION ALL
                    -- A held receipt can only reflect a separate approval of the exact current Issue.
                    SELECT id FROM matches WHERE decision='APPROVED'
                )
                UPDATE project_ideas i SET state=CASE WHEN i.id IN (SELECT id FROM linked) THEN 'LINKED' ELSE 'HOLD' END
                FROM github_projects p WHERE i.project_id=p.id AND p.id=? AND NOT p.paused
                  AND (i.id IN (SELECT id FROM linked) OR (i.state='SENT' AND p.last_attempt_at>=i.sent_at
                    -- A list fetched just after POST can still omit a new Issue. Never retry a write.
                    -- A known but different (or removed) Issue goes straight to manual review.
                    AND (p.last_attempt_at>=i.sent_at+interval '2 minutes' OR EXISTS (
                        SELECT 1 FROM project_issues b WHERE b.project_id=p.id
                            AND (b.number=i.issue_number OR b.github_id=i.github_id)))))
                """,project,project,project);
    }

    ProjectService.Status status(UUID owner, String repo) {
        var rows = db.query("""
                SELECT p.repository, p.last_attempt_at, p.last_success_at, p.last_error, p.paused,
                    coalesce(p.lease_until>now(),false) AS busy,
                    count(*) FILTER (WHERE b.content->>'state'='open') AS opened,
                    count(*) FILTER (WHERE b.content->>'state'='closed') AS closed,
                    count(*) FILTER (WHERE b.decision='PROPOSED' AND b.content->>'state'='open') AS proposed,
                    count(*) FILTER (WHERE b.decision='APPROVED' AND b.content->>'state'='open') AS approved,
                    count(*) FILTER (WHERE b.decision='REJECTED' AND b.content->>'state'='open') AS rejected,
                    coalesce(sum(jsonb_array_length(b.content->'criteria')),0) AS criteria,
                    coalesce(sum(jsonb_array_length(b.content->'blockedBy')),0) AS dependencies,
                    (SELECT count(*) FROM project_issues WHERE project_id=p.id AND NOT present) AS missing
                FROM github_projects p LEFT JOIN project_backlog b ON b.project_id=p.id
                WHERE p.owner_id=? AND lower(p.repository)=lower(?) GROUP BY p.id
                """, (rs, i) -> new ProjectService.Status(rs.getString("repository"), time(rs.getTimestamp("last_attempt_at")),
                time(rs.getTimestamp("last_success_at")), rs.getString("last_error"), rs.getBoolean("busy"),
                rs.getInt("opened"), rs.getInt("closed"), rs.getInt("proposed"), rs.getInt("criteria"),
                rs.getInt("dependencies"), rs.getInt("missing"), rs.getBoolean("paused"),
                rs.getInt("approved"), rs.getInt("rejected")), owner, repo);
        return rows.isEmpty() ? new ProjectService.Status(repo, null, null, null, false, 0, 0, 0, 0, 0, 0, false, 0, 0)
                : rows.getFirst();
    }

    private static Instant time(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    ProjectService.Artifacts artifacts(UUID owner, String repo, int number) {
        return db.query("""
                SELECT a.markdown,a.report,b.content->'criteria',a.sources->'skills',a.sources->'missingSkills',
                       q.stage,q.status,a.author_model,r.reviewer_model,r.report,q.title,a.base_sha,q.rework_round,
                       job.rereview_of IS NOT NULL AS repeated,
                       coalesce((SELECT max(c.part_count) FROM project_code_reviews c JOIN project_task_links l
                           ON l.task_id=c.task_id WHERE l.dev_review=q.feedback_id),1) AS review_parts
                FROM project_pipeline q JOIN github_projects p ON p.id=q.project_id
                JOIN project_backlog b USING(project_id,number,revision)
                JOIN project_analyses a ON a.task_id=q.analysis_id
                LEFT JOIN project_plan_reviews r ON r.task_id=CASE
                    WHEN q.stage IN ('PLAN_REVISION','DEVELOPMENT','REVIEW','DEVELOPMENT_BLOCKED','CODE_REVIEWED','CODE_BLOCKED') THEN q.feedback_id ELSE q.task_id END
                LEFT JOIN project_task_links job ON job.task_id=coalesce(r.task_id,q.task_id)
                WHERE p.owner_id=? AND lower(p.repository)=lower(?) AND q.number=?
                  AND q.decision='APPROVED' AND a.markdown IS NOT NULL
                """, (rs, i) -> {
            try {
                var report = json.readTree(rs.getString(2));
                var criteria = json.readTree(rs.getString(3));
                String graph = AnalysisDocument.diagram(report, criteria);
                String estimate = DevelopmentEstimate.from(report,rs.getInt("review_parts")).describe();
                String review;
                if (rs.getString(10) != null) {
                    var result = PlanReview.validate(json.readTree(rs.getString(10)), criteria.size());
                    review = result.summary() + " · " + PlanRouting.display(rs.getString(9)) + "\n" + result.details();
                    if (!result.passed() && PlanReview.canRepeat(rs.getString(6))) {
                        review += "\n/rereview " + number + " — повторная проверка без правки плана";
                    }
                    if (rs.getInt(13) == 2 && ("OWNER_DECISION".equals(rs.getString(6)) || "MANUAL".equals(rs.getString(6)))) {
                        for (var check : result.report().path("checks")) {
                            if (!PlanReview.required(check).isEmpty()) {
                                review += "\n/revise " + number + " " + check.path("n").asInt()
                                        + " — предпросмотр адресной правки";
                            }
                        }
                    }
                } else if ("UNREVIEWED".equals(rs.getString(6))) {
                    review = "Архивный план без независимого ревью. Для нового анализа нужно повторное одобрение.";
                } else if ("FAILED".equals(rs.getString(7))) {
                    review = "Ревью завершилось ошибкой. Проверьте /progress " + number + ".";
                } else {
                    review = "Ревью ещё не завершено. Разработка заблокирована.";
                }
                if (rs.getBoolean("repeated")) review = "Повторное ревью по запросу владельца\n" + review;
                int cycle = rs.getInt(13);
                int version = "PLAN_REVISION".equals(rs.getString(6)) ? cycle - 1 : cycle;
                String header = "Задача №" + number + " · версия плана " + (version + 1) + (rs.getString(8) == null ? "" :
                        " · автор плана " + PlanRouting.display(rs.getString(8))) + "\n";
                String original = rs.getString(1);
                int marker = original.lastIndexOf("\n## Связь шагов с критериями");
                var md = new StringBuilder(marker < 0 ? original : original.substring(0, marker));
                if (rs.getString(4) != null) {
                    var skills = json.readTree(rs.getString(4));
                    md.append("\n## Навыки из снимка проекта\n\n");
                    skills.fieldNames().forEachRemaining(path -> md.append("- ").append(path)
                            .append(path.equals(ProjectSources.REVIEW_SKILL) ? " · для ревью" : " · для анализа и ревью")
                            .append("\n"));
                    if (rs.getString(5) != null) for (var missing : json.readTree(rs.getString(5))) {
                        md.append("- Отсутствует в снимке · ").append(missing.asText()).append("\n");
                    }
                }
                md.append("\n## Оценка разработки\n\n").append(estimate.replace("\n", "  \n"))
                        .append("\n\n## Независимое ревью\n\n");
                (header + review).lines().forEach(line -> md.append(AnalysisDocument.escape(line)).append("  \n"));
                md.append("\n## Связь шагов с критериями\n\n~~~mermaid\n").append(graph).append("~~~\n");
                var data = ProjectService.DiagramData.from(rs.getString(11), rs.getString(12), report, criteria);
                return new ProjectService.Artifacts(md.toString(), graph, header + review, header + estimate, data);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Invalid stored plan", e);
            }
        }, owner, repo, number).stream().findFirst().orElse(null);
    }

    Page<ProjectService.Entry> list(UUID owner, String repo, Integer number, PageRequest page) {
        var rows = db.query("""
                SELECT b.number, b.revision, b.decision, b.github_updated_at,
                    CASE WHEN ? THEN b.content ELSE (b.content - 'body' - 'criteria')
                        || jsonb_build_object('criteriaCount',jsonb_array_length(b.content->'criteria')) END AS details
                FROM project_backlog b JOIN github_projects p ON p.id=b.project_id
                WHERE p.owner_id=? AND lower(p.repository)=lower(?) AND (?::integer IS NULL OR b.number=?)
                ORDER BY b.number LIMIT ? OFFSET ?
                """, (rs, i) -> new ProjectService.Entry(rs.getInt("number"), rs.getInt("revision"),
                rs.getString("decision"), time(rs.getTimestamp("github_updated_at")),
                "https://github.com/" + repo + "/issues/" + rs.getInt("number"), parse(rs.getString("details"))),
                number != null, owner, repo, number, number, page.getLimit() + 1, page.getOffset());
        int max = Math.min(page.getLimit(), rows.size());
        return new Page<>(rows.subList(0, max), page.getOffset(), rows.size() > max);
    }

    private JsonNode parse(String content) {
        try {
            return json.readTree(Objects.requireNonNull(content));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid stored issue");
        }
    }
}
