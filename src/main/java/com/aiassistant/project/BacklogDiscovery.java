package com.aiassistant.project;

import com.aiassistant.budget.PlanRouting;
import com.aiassistant.context.ChatTokens;
import com.aiassistant.contracts.common.*;
import com.aiassistant.contracts.llm.*;
import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

import static com.aiassistant.project.ProjectAnalysis.postponed;

/** One read-only Sol turn, in the regular background queue, without the owner's memory or tools. */
@Component
class BacklogDiscovery {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ProjectWindow window;
    private final ProjectAdmission admission;
    private final ProjectSources sources;
    private final LlmClient llm;
    private final String model;
    private final int tokens;

    BacklogDiscovery(JdbcTemplate db, ObjectMapper json, ProjectWindow window, ProjectAdmission admission,
                     ProjectSources sources, LlmClient llm, @Value("${assistant.llm.chat-model}") String model,
                     @Value("${assistant.llm.window-tokens}") int tokens) {
        this.db=db;
        this.json=json;
        this.window=window;
        this.admission=admission;
        this.sources=sources;
        this.llm=llm;
        this.model=model;
        this.tokens=tokens;
    }

    record Result(UUID project, String base, String fingerprint, BacklogIdea idea, boolean unchanged) {}
    private record Target(UUID project,long githubId) {}

    private Target target(ExecutionContext ctx) {
        if (!window.ideasEnabled() || ctx.workload()!=ExecutionContext.Workload.BACKGROUND
                || !ctx.getOwnerId().equals(window.owner()) || window.waitReason(Instant.now())!=null) throw postponed();
        var rows=db.query("""
                SELECT q.project_id,q.github_id FROM project_idea_dispatchable q JOIN tasks t ON t.id=q.task_id
                JOIN conversations c ON c.id=t.conversation_id AND c.project_id=q.project_id
                WHERE q.task_id=? AND t.conversation_id=? AND t.status='RUNNING' AND t.source='BACKGROUND'
                  AND q.owner_id=? AND lower(q.repository)=lower(?) AND q.last_success_at>=?
                  AND NOT EXISTS (SELECT 1 FROM tasks WHERE status='QUEUED' AND source<>'BACKGROUND')
                """,(r,i)->new Target(r.getObject(1,UUID.class),r.getLong(2)),ctx.getTaskId(),
                ctx.getConversationId(),ctx.getOwnerId(),window.repository(),window.freshSince(Instant.now()));
        if (rows.isEmpty()) throw postponed();
        return rows.getFirst();
    }

    Result run(ExecutionContext ctx) {
        var target=target(ctx);
        if (!admission.check(Purpose.BACKLOG).ready()) throw postponed();
        Instant until=Instant.now().plusSeconds(45);
        var snapshot=sources.backlog(window.repository(),target.githubId,
                until.isBefore(ctx.getDeadline()) ? until : ctx.getDeadline());
        var input=json.createObjectNode();
        var docs=input.putObject("documents");
        snapshot.path("documents").fields().forEachRemaining(entry -> {
            String path=entry.getKey();
            if (path.startsWith("docs/") || path.endsWith(".cs")) docs.set(path,entry.getValue());
        });
        input.set("codePaths",snapshot.path("codePaths"));
        input.put("pathsTruncated",snapshot.path("codePathsTruncated").asBoolean());
        var issues=input.putArray("issues");
        db.query("""
                SELECT number,content->>'title',decision,content->>'state',
                    left((SELECT string_agg(x->>'text',' · ') FROM jsonb_array_elements(content->'criteria') x),260)
                FROM project_backlog WHERE project_id=? ORDER BY number
                """,r->{
            issues.addObject().put("number",r.getInt(1)).put("title",r.getString(2))
                    .put("decision",r.getString(3)).put("state",r.getString(4)).put("criteria",r.getString(5));
        },target.project);
        input.set("previous",json.valueToTree(db.queryForList("""
                SELECT draft->>'title' FROM project_ideas WHERE project_id=? ORDER BY id DESC LIMIT 50
                """,String.class,target.project)));
        var evidence=input.putObject("evidence");
        db.query("""
                SELECT l.number,l.stage,coalesce(c.verdict,s.outcome),
                    left(coalesce(c.feedback,s.summary,''),240),s.intermediate_passed
                FROM project_task_links l LEFT JOIN project_development_steps s ON s.task_id=l.task_id
                LEFT JOIN project_code_reviews c ON c.task_id=l.task_id
                WHERE l.project_id=? AND (s.task_id IS NOT NULL OR c.task_id IS NOT NULL)
                ORDER BY coalesce(c.created_at,s.created_at) DESC,l.task_id LIMIT 8
                """,(r,i)->{
            String key="Issue "+r.getInt(1)+" "+r.getString(2)+" "+(i+1);
            String summary=r.getString(4);
            var entry=evidence.putObject(key).put("outcome",r.getString(3));
            if (DevlogReport.safe(window.repository(),summary)) entry.put("summary",summary);
            if (r.getObject(5)!=null) entry.put("testsPassed",r.getBoolean(5));
            return key;
        },target.project);
        String base=snapshot.path("base").asText();
        String fingerprint;
        try {
            fingerprint=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest((base+input).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM project_idea_runs WHERE project_id=? AND fingerprint=?
                   AND result IN ('EMPTY','DUPLICATE','UNCHANGED'))
                """,Boolean.class,target.project,fingerprint))) {
            return new Result(target.project,base,fingerprint,null,true);
        }
        var messages=messages(input);
        if (ChatTokens.framing(true)+messages.stream().mapToInt(ChatTokens::message).sum()>tokens-1536
                || bytes(messages)>62000) throw new ContractException(new ErrorInfo(
                    ErrorCode.CONTEXT_OVERFLOW,"Слишком большой снимок для поиска идей.",false));
        target(ctx);
        var response=llm.chat(new ChatRequest(model,messages,List.of(),1536,Purpose.BACKLOG),ctx);
        var msg=response.getMessage();
        if (response.getFinishReason()!=FinishReason.STOP || msg.getRole()!=Role.ASSISTANT
                || !msg.getToolCalls().isEmpty() || msg.getContent()==null) throw AnalysisDocument.invalid();
        return new Result(target.project,base,fingerprint,BacklogIdea.parse(json,msg.getContent(),input),false);
    }

    private int bytes(List<Message> messages) {
        return json.valueToTree(messages).toString().getBytes(StandardCharsets.UTF_8).length;
    }

    private List<Message> messages(ObjectNode input) {
        for (int step=0;;step++) {
            var messages=List.of(new Message(Role.SYSTEM,BacklogIdea.SYSTEM,List.of(),null),
                    new Message(Role.USER,input.toString(),List.of(),null));
            if (step==3 || bytes(messages)<=62000) return messages;
            if (step==0) ((ObjectNode)input.path("documents")).remove("docs/ROADMAP.md");
            else if (step==1) input.path("issues").forEach(i->((ObjectNode)i).remove("criteria"));
            else ((ObjectNode)input.path("documents")).remove("docs/ARCHITECTURE.md");
        }
    }

    // Called with the worker's completion transaction. Compare against the latest sync, including closed tasks.
    void finish(UUID task, Result result) {
        db.queryForObject("SELECT id FROM github_projects WHERE id=? FOR UPDATE",UUID.class,result.project);
        if (!result.unchanged) {
            var calls=db.queryForList("""
                    SELECT model FROM llm_budget_calls WHERE task_id=? AND state='SETTLED'
                        AND operation='CHAT' AND workload='BACKGROUND'
                    """,String.class,task);
            if (!calls.equals(List.of(PlanRouting.planningRoute(Purpose.BACKLOG,true)))) throw AnalysisDocument.invalid();
        }
        String outcome=result.unchanged ? "UNCHANGED" : "EMPTY";
        if (result.idea!=null) {
            boolean duplicate=db.queryForList("""
                    SELECT content->>'title' FROM project_backlog WHERE project_id=?
                    UNION ALL SELECT draft->>'title' FROM project_ideas WHERE project_id=?
                    """,String.class,result.project,result.project).stream().anyMatch(result.idea::overlaps);
            outcome=duplicate ? "DUPLICATE" : "PROPOSED";
            if (!duplicate) db.update("""
                    INSERT INTO project_ideas(project_id,task_id,draft,issue_body) VALUES (?,?,?::jsonb,?)
                    """,result.project,task,json.valueToTree(result.idea).toString(),result.idea.body());
        }
        db.update("""
                UPDATE project_idea_runs SET base_sha=?,fingerprint=?,result=? WHERE task_id=? AND project_id=?
                """,result.base,result.fingerprint,outcome,task,result.project);
    }
}
