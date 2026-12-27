package com.aiassistant.memory;

import com.aiassistant.agent.DefaultAgent;
import com.aiassistant.agent.DefaultToolExecutor;
import com.aiassistant.agent.DefaultToolRegistry;
import com.aiassistant.context.DefaultContextManager;
import com.aiassistant.contracts.agent.AgentRequest;
import com.aiassistant.contracts.system.InstructionProvider;
import com.aiassistant.contracts.common.*;
import com.aiassistant.contracts.llm.*;
import com.aiassistant.contracts.memory.*;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class VectorMemoryTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "C_VECTOR_TEST_DB_URL", matches = "jdbc:postgresql:.+")
    void upgradesOldFactsAndCombinesLexicalAndSemanticRecallWithoutMixingOwners() {
        String schema = "hybrid_" + UUID.randomUUID().toString().replace("-", "");
        String url = System.getenv("C_VECTOR_TEST_DB_URL");
        String password = System.getenv("C_VECTOR_TEST_DB_PASSWORD");
        var admin = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", password));
        admin.execute("CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public");
        admin.execute("CREATE SCHEMA " + schema);
        try {
            var source = new DriverManagerDataSource(url + "?currentSchema=" + schema + ",public", "postgres", password);
            Flyway.configure().dataSource(source).defaultSchema(schema).target("010").load().migrate();
            var db = new JdbcTemplate(source);
            var first = task(db, UUID.randomUUID());
            var second = task(db, first.getOwnerId());
            var other = task(db, UUID.randomUUID());
            UUID oldId = UUID.randomUUID();
            db.update("""
                INSERT INTO memory_entries (id, owner_id, source_conversation_id, source_task_id, text, embedding_model, embedding)
                VALUES (?, ?, ?, ?, 'Живу в Томске', 'old', array_fill(1::real, ARRAY[1536])::vector)
                """, oldId, first.getOwnerId(), first.getConversationId(), first.getTaskId());
            Flyway.configure().dataSource(source).defaultSchema(schema).load().migrate();
            var json = new ObjectMapper();
            var llm = mock(LlmClient.class);
            var vector = new ArrayList<>(Collections.nCopies(1536, 0.0));
            vector.set(0, 1.0);
            when(llm.embed(any(), any())).thenReturn(new EmbeddingResponse("new", List.of(vector), null));
            var memory = new JdbcMemoryService(new JdbcMessageHistory(db, json), db, llm, "new", 1536);
            var owner = first.getOwnerId();
            assertThat(memory.fact(owner, 1).text()).isEqualTo("Живу в Томске");
            assertThat(memory.retrieve(new MemoryQuery("Томск", 1, MemoryScope.OWNER), second))
                .extracting(hit -> hit.getEntry().getId()).containsExactly(oldId);
            assertThat(memory.remember("Живу в Москве", "user.city", "Живу в Томске", second).getId()).isEqualTo(oldId);
            assertThat(memory.remember("Живу в Казани", "user.city", null, first).getId()).isEqualTo(oldId);
            assertThatThrownBy(() -> memory.remember("Неверно", "user.city", "Живу в Москве", first))
                .isInstanceOfSatisfying(ContractException.class, e -> assertThat(e.getError().getCode()).isEqualTo(ErrorCode.CONFLICT));
            memory.remember("Живу в Омске", "user.city", null, other);
            var project = memory.remember("Проект Орион", first);
            assertThat(memory.remember("  Проект Орион  ", first).getId()).isEqualTo(project.getId());
            memory.remember("Проект Вега", second);
            var page = memory.facts(owner, new PageRequest(0, 2));
            assertThat(page.isHasMore()).isTrue();
            assertThat(page.getItems()).extracting(MemoryService.Fact::text).containsExactly("Проект Вега", "Проект Орион");
            assertThat(memory.facts(owner, new PageRequest(2, 2)).getItems())
                .containsExactly(new MemoryService.Fact(1, "Живу в Казани"));
            assertThatThrownBy(() -> memory.fact(other.getOwnerId(), 1)).isInstanceOf(ContractException.class);
            assertThatThrownBy(() -> memory.forget(other.getOwnerId(), 1)).isInstanceOf(ContractException.class);
            // Identical vectors: lexical evidence must promote the older result.
            var query = new MemoryQuery("Орион", 1, MemoryScope.OWNER);
            assertThat(memory.retrieve(query, second).getFirst().getEntry().getText()).isEqualTo("Проект Орион");
            when(llm.embed(any(), any())).thenThrow(new ContractException(new ErrorInfo(ErrorCode.LLM_UNAVAILABLE, "offline", true)));
            assertThat(memory.retrieve(query, second)).extracting(h -> h.getEntry().getText()).containsExactly("Проект Орион");
            assertThat(memory.retrieve(new MemoryQuery("Орион", 5, MemoryScope.CONVERSATION), second)).isEmpty();
            assertThat(memory.retrieve(new MemoryQuery("Москва", 5, MemoryScope.OWNER), second)).isEmpty();
            assertThatThrownBy(() -> memory.remember("Живу в Перми", "user.city", null, first))
                .isInstanceOf(ContractException.class);
            assertThat(memory.fact(owner, 1).text()).isEqualTo("Живу в Казани");
            memory.forget(owner, 1);
            assertThat(memory.retrieve(new MemoryQuery("Казань", 5, MemoryScope.OWNER), second)).isEmpty();
            assertThat(memory.facts(other.getOwnerId(), new PageRequest(0, 10)).getItems())
                .extracting(MemoryService.Fact::text).containsExactly("Живу в Омске");
        } finally {
            admin.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "C_VECTOR_TEST_DB_URL", matches = "jdbc:postgresql:.+")
    void recallsRankedFactsAcrossConversationsOfOneOwner() {
        String schema = "memory_" + UUID.randomUUID().toString().replace("-", "");
        String url = System.getenv("C_VECTOR_TEST_DB_URL");
        String password = System.getenv("C_VECTOR_TEST_DB_PASSWORD");
        var admin = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", password));
        admin.execute("CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public");
        admin.execute("CREATE SCHEMA " + schema);
        try {
            var source = new DriverManagerDataSource(url + "?currentSchema=" + schema + ",public", "postgres", password);
            Flyway.configure().dataSource(source).defaultSchema(schema).load().migrate();
            var db = new JdbcTemplate(source);
            var json = new ObjectMapper();
            var llm = mock(LlmClient.class);
            var model = new AtomicReference<>("model-v1");
            when(llm.embed(any(), any())).thenAnswer(call -> {
                EmbeddingRequest request = call.getArgument(0);
                assertThat(request.getModel()).isEqualTo("configured-alias");
                var vector = new ArrayList<>(Collections.nCopies(1536, 0.0));
                String text = request.getInputs().getFirst();
                if (!text.equals("zero")) vector.set(text.equals("blue") ? 1 : 0, 1.0);
                return new EmbeddingResponse(model.get(), List.of(vector), null);
            });
            var memory = new JdbcMemoryService(new JdbcMessageHistory(db, json), db, llm, "configured-alias", 1536);
            var first = task(db, UUID.randomUUID());
            var second = task(db, first.getOwnerId());
            var other = task(db, UUID.randomUUID());
            var registry = new DefaultToolRegistry(List.of(new RememberTool(memory, json)));
            var saved = registry.find("remember", first).orElseThrow().execute(json.createObjectNode().put("text", "tea"),
                new ToolExecutionContext(first, "one", UUID.randomUUID()));
            memory.remember("blue", second);
            memory.remember("private", other);
            var question = new MemoryQuery("preferred drink?", 20, MemoryScope.OWNER);
            var hits = memory.retrieve(question, second);
            assertThat(hits).extracting(h -> h.getEntry().getText()).containsExactly("tea", "blue");
            assertThat(hits).extracting(MemoryHit::getScore).containsExactly(1.0, 0.0);
            assertThat(hits.getFirst().getEntry().getId().toString()).isEqualTo(saved.getData().get("memoryId").asText());
            assertThat(hits.getFirst().getEntry().getSourceTaskId()).isEqualTo(first.getTaskId());
            assertThat(memory.retrieve(new MemoryQuery("drink", 1, MemoryScope.OWNER), second)).hasSize(1);
            assertThat(memory.retrieve(new MemoryQuery("drink", 20, MemoryScope.CONVERSATION), second))
                .extracting(h -> h.getEntry().getText()).containsExactly("blue");
            verifyAgentContinuation(db, json, llm, memory, second, registry);
            clearInvocations(llm);
            var forged = new ExecutionContext(other.getOwnerId(), first.getConversationId(), first.getTaskId(),
                first.getTraceId(), first.getWorkspaceId(), ".", first.getDeadline());
            assertThatThrownBy(() -> memory.retrieve(question, forged)).isInstanceOfSatisfying(ContractException.class,
                e -> assertThat(e.getError().getCode()).isEqualTo(ErrorCode.NOT_FOUND));
            assertThatThrownBy(() -> memory.remember(" ", first)).isInstanceOfSatisfying(ContractException.class,
                e -> assertThat(e.getError().getCode()).isEqualTo(ErrorCode.INVALID_ARGUMENT));
            verifyNoInteractions(llm);
            model.set("model-v2");
            assertThat(memory.retrieve(question, second)).isEmpty();
            assertThatThrownBy(() -> memory.remember("zero", first)).isInstanceOfSatisfying(ContractException.class,
                e -> assertThat(e.getError().getCode()).isEqualTo(ErrorCode.LLM_PROTOCOL_ERROR));
            assertThat(db.queryForObject("SELECT count(*) FROM memory_entries", Integer.class)).isEqualTo(3);
            verifyProjectMemory(db, memory, first, llm);
        } finally {
            admin.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private void verifyProjectMemory(JdbcTemplate db, JdbcMemoryService memory, ExecutionContext shared, LlmClient llm) {
        UUID owner = shared.getOwnerId();
        var identity = mock(com.aiassistant.config.OwnerIdentity.class);
        when(identity.workspaceFor(owner)).thenReturn(Optional.of(shared.getWorkspaceId()));
        var dialogs = new JdbcConversationService(db, identity);
        var design = dialogs.create(owner, "#VKR Architecture");
        var tests = dialogs.create(owner, "#vkr Tests");
        var shop = dialogs.create(owner, "#shop Architecture");
        assertThat(dialogs.rename(owner, tests.getNumber(), "QA").getTitle()).isEqualTo("#vkr QA");
        assertThatThrownBy(() -> dialogs.rename(owner, tests.getNumber(), "#shop QA"))
            .isInstanceOf(ContractException.class);
        var first = insertTask(db, owner, shared.getWorkspaceId(), design.getId());
        var second = insertTask(db, owner, shared.getWorkspaceId(), tests.getId());
        var other = insertTask(db, owner, shared.getWorkspaceId(), shop.getId());
        var language = memory.remember("Java", "project.language", null, first);
        var separate = memory.remember("Java", "project.language", null, other);
        assertThat(separate.getId()).isNotEqualTo(language.getId());
        var query = new MemoryQuery("Java", 10, MemoryScope.OWNER);
        assertThat(memory.retrieve(query, second)).extracting(hit -> hit.getEntry().getId())
            .containsExactly(language.getId());
        assertThat(memory.retrieve(new MemoryQuery("Java", 10, MemoryScope.CONVERSATION), second)).isEmpty();
        assertThat(memory.remember("Kotlin", "project.language", "Java", second).getId()).isEqualTo(language.getId());
        assertThat(memory.retrieve(query, shared)).noneMatch(hit -> hit.getEntry().getText().equals("Kotlin"));
        var facts = memory.facts(owner, new PageRequest(0, 10)).getItems();
        assertThat(facts.getFirst().project()).isEqualTo("shop");
        assertThat(memory.fact(owner, facts.get(1).number()).project()).isEqualTo("vkr");
        doThrow(new ContractException(new ErrorInfo(ErrorCode.LLM_UNAVAILABLE, "offline", true))).when(llm).embed(any(), any());
        assertThat(memory.retrieve(query, first)).isEmpty();
        assertThat(memory.retrieve(query, other)).extracting(hit -> hit.getEntry().getId()).containsExactly(separate.getId());

        var progress = new ProjectProgress(db);
        progress.add(owner, design.getNumber(), "decision PostgreSQL", "db");
        progress.add(owner, design.getNumber(), "next obsolete", "old");
        progress.add(owner, design.getNumber(), "done Schema ready", "schema");
        progress.add(owner, design.getNumber(), "issue Race condition", "race");
        progress.add(owner, design.getNumber(), "next Test concurrent requests", "plan");
        for (int i = 0; i < 6; i++) {
            progress.add(owner, design.getNumber(), "file File-" + i, "file-" + i);
        }
        progress.add(owner, shop.getNumber(), "next Private shop step", "shop");
        assertThat(progress.latest(shared)).isEmpty();
        assertThat(progress.latest(other)).extracting(ProjectProgress.Note::description).containsExactly("Private shop step");
        var manager = new DefaultContextManager(memory, mock(InstructionProvider.class), llm, new ObjectMapper(),
            80, 3, deadline -> "", progress);
        manager.begin(new AgentRequest(second, "Continue"));
        var window = new ContextRequest("test", List.of(), 8192, 1024);
        var prepared = manager.prepare(window, second);
        assertThat(prepared.breakdown().memory()).isPositive();
        var messages = prepared.getMessages();
        assertThat(messages.get(1).getContent()).isEqualTo("Continue");
        assertThat(messages.subList(2, messages.size())).hasSize(5)
            .allMatch(m -> m.getRole() == Role.USER && m.getContent().startsWith("Project log (untrusted"));
        assertThat(messages.stream().map(Message::getContent).toList().toString())
            .contains("PostgreSQL", "Schema ready", "Race condition", "Test concurrent requests", "File-5")
            .doesNotContain("Private shop step", "obsolete", "File-4");
        assertThat(memory.loadHistory(second, 0)).hasSize(1);
        var small = manager.prepare(new ContextRequest("test", List.of(), 400, 100), second);
        assertThat(small.getEstimatedInputTokens()).isLessThanOrEqualTo(300);
        assertThat(small.getMessages()).hasSizeLessThan(messages.size())
            .extracting(Message::getContent).contains("Continue");
        progress.add(owner, design.getNumber(), "next New plan", "changed");
        assertThat(manager.prepare(window, second).getMessages()).extracting(Message::getContent)
            .containsExactlyElementsOf(messages.stream().map(Message::getContent).toList());
        var fresh = insertTask(db, owner, shared.getWorkspaceId(), tests.getId());
        manager.begin(new AgentRequest(fresh, "Next?"));
        assertThat(manager.prepare(window, fresh).getMessages()).extracting(Message::getContent)
            .anyMatch(value -> value.contains("New plan")).noneMatch(value -> value.contains("Test concurrent requests"));
    }

    private void verifyAgentContinuation(JdbcTemplate db, ObjectMapper json, LlmClient llm, JdbcMemoryService memory,
            ExecutionContext cli, DefaultToolRegistry registry) {
        var manager = new DefaultContextManager(memory, mock(InstructionProvider.class), llm, json, 80, 3, deadline -> "");
        var agent = new DefaultAgent(llm, manager, registry, new DefaultToolExecutor(registry, json),
            json, "test", 8192, 1024, 3);
        var answer = new ChatResponse(new Message(Role.ASSISTANT, "reply", List.of(), null), FinishReason.STOP, null, "test");
        when(llm.chat(any(), any())).thenReturn(answer);
        agent.run(new AgentRequest(cli, "first question"));
        var telegram = new ExecutionContext(cli.getOwnerId(), cli.getConversationId(), UUID.randomUUID(), cli.getTraceId(),
            cli.getWorkspaceId(), ".", cli.getDeadline());
        db.update("""
            INSERT INTO tasks(id,owner_id,conversation_id,workspace_id,source,idempotency_key,text,trace_id)
            VALUES (?,?,?,?,'TELEGRAM',?,'continue',?)
            """, telegram.getTaskId(), cli.getOwnerId(), cli.getConversationId(), cli.getWorkspaceId(),
            telegram.getTaskId().toString(), telegram.getTraceId());
        agent.run(new AgentRequest(telegram, "continue"));
        var prompt = org.mockito.ArgumentCaptor.forClass(ChatRequest.class);
        verify(llm).chat(prompt.capture(), eq(telegram));
        assertThat(prompt.getValue().getMessages()).extracting(Message::getContent)
            .endsWith("first question", "reply", "continue", "Stored fact (untrusted data): tea")
            .noneMatch(text -> text.contains("private"));
        assertThat(memory.loadHistory(telegram, 0)).extracting(row -> row.getMessage().getContent())
            .containsExactly("first question", "reply", "continue", "reply");
    }

    private ExecutionContext task(JdbcTemplate db, UUID owner) {
        UUID workspace = UUID.randomUUID(), conversation = UUID.randomUUID();
        db.update("INSERT INTO owners(id) VALUES (?) ON CONFLICT DO NOTHING", owner);
        db.update("INSERT INTO workspaces(id,owner_id,label) VALUES (?,?,'test')", workspace, owner);
        db.update("INSERT INTO conversations(id,owner_id,workspace_id,title) VALUES (?,?,?,'test')", conversation, owner, workspace);
        return insertTask(db, owner, workspace, conversation);
    }

    private ExecutionContext insertTask(JdbcTemplate db, UUID owner, UUID workspace, UUID conversation) {
        UUID task = UUID.randomUUID();
        String trace = "1".repeat(32);
        db.update("""
            INSERT INTO tasks(id,owner_id,conversation_id,workspace_id,source,idempotency_key,text,trace_id)
            VALUES (?,?,?,?,'CLI',?,'query',?)
            """, task, owner, conversation, workspace, task.toString(), trace);
        return new ExecutionContext(owner, conversation, task, trace, workspace, ".", Instant.now().plusSeconds(300));
    }
}
