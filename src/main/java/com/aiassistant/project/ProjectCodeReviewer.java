package com.aiassistant.project;

import com.aiassistant.budget.PlanRouting;
import com.aiassistant.contracts.agent.AgentResult;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ChatRequest;
import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import com.aiassistant.contracts.llm.FinishReason;
import com.aiassistant.contracts.llm.LlmClient;
import com.aiassistant.contracts.llm.Role;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A read-only second opinion on one immutable, locally tested development step. */
@Component
class ProjectCodeReviewer {
    private static final String ASTRA = PlanRouting.planningRoute(Purpose.REVIEW,true);
    private static final String SOL = PlanRouting.planningRoute(Purpose.DEVELOPMENT,true);
    private final JdbcTemplate db;
    private final ProjectAdmission admission;
    private final ProjectWindow window;
    private final DevelopmentGit git;
    private final GitHubIssues github;
    private final ObjectMapper json;
    private final LlmClient llm;
    private final String model;
    private final int tokens;

    ProjectCodeReviewer(JdbcTemplate db, ProjectAdmission admission, ProjectWindow window, DevelopmentGit git,
                        GitHubIssues github, ObjectMapper json, LlmClient llm,
                        @Value("${assistant.llm.chat-model}") String model,
                        @Value("${assistant.llm.window-tokens}") int tokens) {
        this.db=db;
        this.admission=admission;
        this.window=window;
        this.git=git;
        this.github=github;
        this.json=json;
        this.llm=llm;
        this.model=model;
        this.tokens=tokens;
    }

    private record Work(DevelopmentGit.Target target, long githubId, UUID step, int part, JsonNode issue,
                        JsonNode plan, JsonNode sources, String checks, String image, String answers) {}
    record Result(DevelopmentGit.Target target, UUID step, int part, int total, String fingerprint,
                  JsonNode report, CodeReview.Decision decision) {
        AgentResult answer() {
            return new AgentResult("Ревью кода · "+target.parent().substring(0,8)+" · "+part+"/"+total
                    +" · "+decision.verdict(),1);
        }
    }

    Result run(ExecutionContext context) {
        if (context.workload()!=ExecutionContext.Workload.BACKGROUND || !window.codeReviewEnabled()
                || !window.owner().equals(context.getOwnerId()) || ASTRA.equals(SOL)) throw DevelopmentGit.conflict();
        var rows=db.query("""
                SELECT q.number,q.revision,q.decision_version,l.dev_review,p.github_id,a.base_sha,
                       s.commit_sha,l.code_step,l.code_part,b.content::text,a.report::text,a.sources::text,s.checks,s.image_digest,
                       (SELECT coalesce(jsonb_agg(jsonb_build_object('question',x.question,'answer',x.answer)
                           ORDER BY x.id),'[]'::jsonb)::text FROM project_task_links h
                        JOIN project_questions x ON x.task_id=h.task_id
                        WHERE h.project_id=q.project_id AND h.number=q.number AND h.revision=q.revision
                          AND (h.decision_version=q.decision_version OR
                               (h.rework_round>=2 AND h.stage='PLAN_REVISION'
                                AND h.decision_version=q.decision_version-2 AND NOT x.options @> jsonb_build_array(x.answer)))
                          AND x.answer IS NOT NULL AND x.answered_at<=a.created_at) AS answers
                FROM project_dispatchable q JOIN project_task_links l ON l.task_id=q.task_id
                JOIN github_projects p ON p.id=q.project_id
                JOIN project_development_steps s ON s.task_id=l.code_step
                JOIN project_task_links d ON d.task_id=s.task_id AND d.dev_review=l.dev_review
                    AND d.dev_turn=l.dev_turn AND d.code_round=l.code_round AND d.stage='DEVELOPMENT'
                    AND d.number=q.number AND d.project_id=q.project_id AND d.revision=q.revision
                    AND d.decision_version=q.decision_version
                JOIN tasks done ON done.id=d.task_id AND done.status='SUCCEEDED'
                JOIN project_plan_reviews r ON r.task_id=l.dev_review AND r.passed
                JOIN project_analyses a ON a.task_id=q.analysis_id
                JOIN project_issue_versions b ON b.project_id=q.project_id AND b.number=q.number AND b.revision=q.revision
                JOIN tasks t ON t.id=q.task_id
                WHERE q.stage='REVIEW' AND q.status='RUNNING' AND q.decision='APPROVED' AND q.task_id=?
                    AND t.source='BACKGROUND' AND q.owner_id=? AND t.conversation_id=? AND lower(q.repository)=lower(?)
                    AND q.last_success_at>=?
                    AND (SELECT count(*)=1 AND bool_and(c.state='SETTLED' AND c.model=? AND c.routing_reason IN ('DEVELOPMENT','DEVELOPMENT_BELOW_10_PERCENT'))
                         FROM llm_budget_calls c WHERE c.task_id=s.task_id AND c.operation='CHAT')
                """,(rs,i) -> new Work(new DevelopmentGit.Target(rs.getObject(4,UUID.class),rs.getInt(1),
                        rs.getInt(2),rs.getLong(3),rs.getString(6),rs.getString(7)),rs.getLong(5),
                        rs.getObject(8,UUID.class),rs.getInt(9),decode(rs.getString(10)),decode(rs.getString(11)),
                        decode(rs.getString(12)),rs.getString(13),rs.getString(14),rs.getString(15)),
                context.getTaskId(),context.getOwnerId(),context.getConversationId(),window.repository(),
                window.freshSince(Instant.now()),SOL);
        if (rows.size()!=1) throw DevelopmentGit.conflict();
        Work work=rows.getFirst();
        if (!admission.check(Purpose.REVIEW).ready()) throw ProjectAnalysis.postponed();
        ProjectDeveloper.verifyBase(github,window.repository(),work.githubId(),work.target(),context);
        var batch=new CodeReview(json,tokens,work.target(),work.issue(),work.plan(),work.sources(),work.checks(),work.image(),work.answers())
                .prepare(git.diff(work.target()));
        int total=batch.parts().size();
        if (work.part()<1 || work.part()>total) throw DevelopmentGit.conflict();
        int criteria=work.issue().path("criteria").size();
        var reports=new ArrayList<>(db.query("""
                SELECT l.code_part,c.report::text FROM project_task_links l JOIN project_code_reviews c ON c.task_id=l.task_id
                JOIN tasks t ON t.id=l.task_id WHERE l.code_step=? AND c.commit_sha=? AND c.base_sha=?
                   AND c.fingerprint=? AND c.part_count=? AND c.verdict='MORE' AND c.reviewer_model=?
                   AND t.status='SUCCEEDED' ORDER BY l.code_part
                """,(rs,i) -> {
                    if (rs.getInt(1)!=i+1 || i>=total) throw DevelopmentGit.conflict();
                    return CodeReview.validate(json,rs.getString(2),batch.parts().get(i),criteria);
                },work.step(),work.target().parent(),work.target().base(),batch.fingerprint(),total,ASTRA));
        if (reports.size()!=work.part()-1) throw DevelopmentGit.conflict();
        if (window.waitReason(Instant.now())!=null || !Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM project_dispatchable WHERE task_id=? AND status='RUNNING' AND last_success_at>=?)
                    AND NOT EXISTS(SELECT 1 FROM tasks WHERE source<>'BACKGROUND' AND status='QUEUED')
                """,Boolean.class,context.getTaskId(),window.freshSince(Instant.now())))) throw ProjectAnalysis.postponed();
        var part=batch.parts().get(work.part()-1);
        var response=llm.chat(new ChatRequest(model,part.messages(),List.of(),CodeReview.OUTPUT,Purpose.REVIEW),
                context.reserveTime(Duration.ofSeconds(15)));
        var reply=response.getMessage();
        if (response.getFinishReason()!=FinishReason.STOP || reply.getRole()!=Role.ASSISTANT ||
                !reply.getToolCalls().isEmpty() || reply.getContent()==null) throw AnalysisDocument.invalid();
        var report=CodeReview.validate(json,reply.getContent(),part,criteria);
        reports.add(report);
        ProjectDeveloper.verifyBase(github,window.repository(),work.githubId(),work.target(),context);
        return new Result(work.target(),work.step(),work.part(),total,batch.fingerprint(),report,
                CodeReview.decide(reports,total,criteria));
    }

    private JsonNode decode(String data) { return AnalysisDocument.decode(json,data); }

    // Same transaction as tasks.succeed. Never write the branch, post a comment or merge.
    boolean save(UUID task, Result result, String route) {
        if (!ASTRA.equals(route) || !window.codeReviewEnabled()) return false;
        db.queryForObject("""
                SELECT p.id FROM github_projects p JOIN project_task_links l ON p.id=l.project_id
                WHERE l.task_id=? FOR UPDATE OF p
                """,UUID.class,task);
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM project_dispatchable q JOIN project_analyses a ON a.task_id=q.analysis_id
                    WHERE q.task_id=? AND q.status='RUNNING' AND q.stage='REVIEW' AND q.feedback_id=?
                      AND q.code_step=? AND q.code_part=? AND q.dev_commit=? AND a.base_sha=?
                      AND q.decision='APPROVED' AND q.owner_id=? AND lower(q.repository)=lower(?))
                """,Boolean.class,task,result.target().review(),result.step(),result.part(),result.target().parent(),
                result.target().base(),window.owner(),window.repository()))) return false;
        git.requireTip(result.target());
        db.update("""
                INSERT INTO project_code_reviews(task_id,base_sha,commit_sha,reviewer_model,fingerprint,part_count,
                                                 verdict,report,feedback,missing)
                VALUES (?,?,?,?,?,?,?,?::jsonb,?,ARRAY(SELECT jsonb_array_elements_text(?::jsonb)::int))
                """,task,result.target().base(),result.target().parent(),route,result.fingerprint(),result.total(),
                result.decision().verdict(),result.report().toString(),result.decision().feedback(),
                json.valueToTree(result.decision().missing()).toString());
        return true;
    }
}
