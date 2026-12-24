package com.aiassistant.memory;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.contracts.memory.ContextSummary;
import com.aiassistant.contracts.memory.ContextRequest;
import com.aiassistant.contracts.agent.AgentRequest;
import com.aiassistant.contracts.system.InstructionProvider;
import com.aiassistant.context.DefaultContextManager;
import com.aiassistant.gateway.GatewayFixture;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.databind.JsonNode;
import static org.mockito.Mockito.mock;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "C_HISTORY_TEST_DB_URL", matches = "jdbc:postgresql:.+")
class JdbcMessageHistoryTest {
    @Test
    void persistsOrderedHistoryAndDeduplicatesConcurrentRequests() throws Exception {
        String url = System.getenv("C_HISTORY_TEST_DB_URL");
        String schema = "history_" + UUID.randomUUID().toString().replace("-", "");
        var source = new DriverManagerDataSource(url, System.getenv("C_HISTORY_TEST_DB_USER"),
            System.getenv("C_HISTORY_TEST_DB_PASSWORD"));
        var admin = new JdbcTemplate(source);
        admin.execute("CREATE SCHEMA " + schema);
        try {
            source.setSchema(schema);
            Flyway.configure().dataSource(source).defaultSchema(schema).target("004").load().migrate();
            var db = new JdbcTemplate(source);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
            var history = new JdbcMessageHistory(db, new ObjectMapper());
            UUID owner = UUID.randomUUID(), workspace = UUID.randomUUID(), conversation = UUID.randomUUID();
            UUID task = UUID.randomUUID();
            String trace = "1".repeat(32);
            var context = new ExecutionContext(owner, conversation, task, trace, workspace, ".", Instant.now().plusSeconds(60));
            db.update("INSERT INTO owners(id) VALUES (?)", owner);
            db.update("INSERT INTO workspaces(id,owner_id,label) VALUES (?,?,'test')", workspace, owner);
            db.update("INSERT INTO conversations(id,owner_id,workspace_id,title) VALUES (?,?,?,'test')", conversation, owner, workspace);
            db.update("""
                INSERT INTO tasks(id,owner_id,conversation_id,workspace_id,source,idempotency_key,text,trace_id)
                VALUES (?,?,?,?,'CLI','key','hello',?)
                """, task, owner, conversation, workspace, trace);
            var user = new Message(Role.USER, "hello", List.of(), null);
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                var first = threads.submit(() -> tx.execute(s -> history.append(user, context, 0)));
                var retry = threads.submit(() -> tx.execute(s -> history.append(user, context, 0)));
                assertThat(first.get().getId()).isEqualTo(retry.get().getId());
            }
            assertThatThrownBy(() -> tx.execute(s -> history.append(new Message(Role.USER, "different", List.of(), null), context, 0)))
                .isInstanceOfSatisfying(ContractException.class, e -> assertThat(e.getError().getCode()).isEqualTo(ErrorCode.CONFLICT));
            var call = new ToolCall("one", "read_file", "{}");
            tx.execute(s -> history.append(new Message(Role.ASSISTANT, null, List.of(call), null), context, 1));
            tx.execute(s -> history.append(new Message(Role.TOOL, "{}", List.of(), "one"), context, 2));
            var reloaded = new JdbcMessageHistory(new JdbcTemplate(source), new ObjectMapper()).loadHistory(context, 1);
            assertThat(reloaded).extracting(m -> m.getSequence()).containsExactly(2L, 3L);
            assertThat(reloaded.getFirst().getMessage().getToolCalls().getFirst().getId()).isEqualTo("one");
            assertThat(reloaded.getLast().getMessage().getToolCallId()).isEqualTo("one");
            tx.executeWithoutResult(s -> history.saveSummary(new ContextSummary("complete group", 3, Instant.now()), context));
            tx.executeWithoutResult(s -> history.saveSummary(new ContextSummary("stale summary", 1, Instant.now()), context));
            var restoredStore = new JdbcMessageHistory(new JdbcTemplate(source), new ObjectMapper());
            assertThat(restoredStore.loadSummary(context).orElseThrow().getText()).isEqualTo("complete group");
            assertThat(restoredStore.loadHistory(context, 0)).hasSize(3);
            verifyCompactionAcrossTasks(db, tx, history, context);
            var foreign = new ExecutionContext(UUID.randomUUID(), conversation, task, trace, workspace, ".", context.getDeadline());
            assertThatThrownBy(() -> history.loadHistory(foreign, 0)).isInstanceOfSatisfying(ContractException.class,
                e -> assertThat(e.getError().getCode()).isEqualTo(ErrorCode.NOT_FOUND));
        } finally {
            source.setSchema(null);
            admin.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private void verifyCompactionAcrossTasks(JdbcTemplate db, TransactionTemplate tx, JdbcMessageHistory history,
            ExecutionContext old) throws Exception {
        var mapper = new ObjectMapper();
        var received = new AtomicReference<JsonNode>();
        var compactionCalls = new AtomicInteger();
        var proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/v1/chat/completions", exchange -> {
            compactionCalls.incrementAndGet();
            received.set(mapper.readTree(exchange.getRequestBody()));
            byte[] response = """
                {"model":"test","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"condensed"}}]}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) { body.write(response); }
        });
        proxy.start();
        try {
            tx.execute(s -> history.append(new Message(Role.ASSISTANT, "old fact ".repeat(100), List.of(), null), old, 3));
            tx.execute(s -> history.append(new Message(Role.ASSISTANT, "latest answer", List.of(), null), old, 4));
            UUID task = UUID.randomUUID();
            db.update("""
                INSERT INTO tasks(id,owner_id,conversation_id,workspace_id,source,idempotency_key,text,trace_id)
                VALUES (?,?,?,?,'CLI','next','continue',?)
                """, task, old.getOwnerId(), old.getConversationId(), old.getWorkspaceId(), old.getTraceId());
            var context = new ExecutionContext(old.getOwnerId(), old.getConversationId(), task, old.getTraceId(),
                old.getWorkspaceId(), ".", Instant.now().plusSeconds(60));
            var llm = GatewayFixture.client(mapper, "http://127.0.0.1:" + proxy.getAddress().getPort(), "", 1536);
            var memory = org.mockito.Mockito.spy(new JdbcMemoryService(history, db, llm, "embedding", 1536));
            org.mockito.Mockito.doReturn(List.of()).when(memory).retrieve(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
            var manager = new DefaultContextManager(memory, mock(InstructionProvider.class), llm, mapper, 70, 3, deadline -> "");
            tx.executeWithoutResult(s -> manager.begin(new AgentRequest(context, "continue")));
            var request = new ContextRequest("test", List.of(), 1900, 100);
            var prepared = manager.prepare(request, context);
            assertThat(prepared.isCompacted()).isTrue();
            assertThat(received.get().has("tools")).isFalse();
            assertThat(received.get().path("messages").toString()).contains("complete group", "old fact");
            assertThat(prepared.getMessages()).extracting(Message::getContent).endsWith("latest answer", "continue");
            assertThat(history.loadSummary(context).orElseThrow().getThroughSequence()).isEqualTo(4);
            assertThat(history.loadSummary(context).orElseThrow().getText()).isEqualTo("condensed");
            assertThat(history.loadHistory(context, 0)).hasSize(6);
            var next = manager.prepare(request, context);
            assertThat(next.isCompacted()).isFalse();
            assertThat(next.getMessages()).extracting(Message::getContent).anyMatch(text -> text.contains("condensed"));
            assertThat(compactionCalls.get()).isEqualTo(1);
        } finally {
            proxy.stop(0);
        }
    }
}
