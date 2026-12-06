package com.aiassistant.integrations.github;

import com.aiassistant.agent.DefaultToolExecutor;
import com.aiassistant.agent.DefaultToolRegistry;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.llm.ToolCall;
import com.aiassistant.integrations.PublicApiHttp;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GitHubToolsTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PublicApiHttp http = mock(PublicApiHttp.class);

    @Test
    void mapsRepositorySearchWithoutCredentials() throws Exception {
        when(http.get(any(), anyMap(), any())).thenReturn(json.readTree("""
            {"total_count":2,"incomplete_results":false,"items":[
              {"full_name":"octocat/Hello-World","html_url":"https://github.com/octocat/Hello-World","description":null}
            ]}
            """));
        var context = context();
        var result = executor(http).execute(new ToolCall("search", "github_search",
                "{\"query\":\"hello world\",\"limit\":1}"), context);
        assertNull(result.getError());
        assertEquals("octocat/Hello-World", result.getData().path("results").get(0).path("title").asText());
        assertEquals("", result.getData().path("results").get(0).path("description").asText());
        assertTrue(result.isTruncated());
        verify(http).get(eq(URI.create("https://api.github.com/search/repositories?q=hello%20world&per_page=1")),
                argThat(headers -> !headers.containsKey("Authorization")), eq(context.getDeadline()));
    }

    @Test
    void encodesPathAndRefAndTruncatesDecodedText() throws Exception {
        String content = "а".repeat(2050);
        when(http.get(any(), anyMap(), any())).thenReturn(json.createObjectNode()
                .put("type", "file").put("encoding", "base64")
                .put("content", Base64.getMimeEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8)))
                .put("html_url", "https://github.com/octocat/Hello-World/blob/main/docs/Some%20file.txt"));
        var result = executor(http).execute(new ToolCall("read", "github_read_file", """
            {"repository":"octocat/Hello-World","path":"docs/Some file.txt","ref":"feature/a+b"}
            """), context());
        assertNull(result.getError());
        assertEquals("а".repeat(2048), result.getData().path("content").asText());
        assertTrue(result.isTruncated());
        verify(http).get(eq(URI.create("https://api.github.com/repos/octocat/Hello-World/contents/docs/Some%20file.txt?ref=feature%2Fa%2Bb")),
                anyMap(), any());
    }

    @Test
    void rejectsTraversalAndPreservesNotFound() throws Exception {
        when(http.get(any(), anyMap(), any())).thenThrow(PublicApiHttp.failure(ErrorCode.NOT_FOUND, "Missing", false));
        var executor = executor(http);
        var invalid = executor.execute(new ToolCall("read", "github_read_file",
                "{\"repository\":\"octocat/Hello-World\",\"path\":\"docs/../README\"}"), context());
        assertEquals(ErrorCode.INVALID_ARGUMENT, invalid.getError().getCode());
        verifyNoInteractions(http);
        var missing = executor.execute(new ToolCall("read", "github_read_file",
                "{\"repository\":\"octocat/Hello-World\",\"path\":\"absent\"}"), context());
        assertEquals(ErrorCode.NOT_FOUND, missing.getError().getCode());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_PUBLIC_GITHUB_TESTS", matches = "true")
    void searchesAndReadsFromPublicGitHub() throws Exception {
        var executor = executor(new PublicApiHttp(json));
        var search = executor.execute(new ToolCall("search", "github_search",
                "{\"query\":\"Hello-World in:name user:octocat\",\"limit\":5}"), context());
        assertNull(search.getError(), () -> String.valueOf(search.getError()));
        assertTrue(search.getData().path("results").valueStream()
                .anyMatch(item -> "octocat/Hello-World".equals(item.path("title").asText())));
        var read = executor.execute(new ToolCall("read", "github_read_file",
                "{\"repository\":\"octocat/Hello-World\",\"path\":\"README\"}"), context());
        assertNull(read.getError(), () -> String.valueOf(read.getError()));
        assertTrue(read.getData().path("content").asText().contains("Hello World"));
    }

    private DefaultToolExecutor executor(PublicApiHttp client) throws Exception {
        var tools = new GitHubTools(client, json);
        return new DefaultToolExecutor(new DefaultToolRegistry(List.of(tools.githubSearch(), tools.githubReadFile())), json);
    }

    private static ExecutionContext context() {
        return new ExecutionContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "1".repeat(32),
                UUID.randomUUID(), ".", Instant.now().plusSeconds(20));
    }
}
