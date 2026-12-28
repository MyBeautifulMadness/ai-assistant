package com.aiassistant.project;

import com.aiassistant.context.ChatTokens;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.integrations.PublicApiHttp;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectSourcesTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void rejectsMovedReposIncompleteTreesMissingRulesAndSymlinksBeforeReadingAnyBlobs() {
        var github = mock(GitHubIssues.class);
        var source = new ProjectSources(github, json);
        String repo = "team/game";
        var deadline = Instant.now().plusSeconds(30);
        var info = json.createObjectNode().put("full_name", repo).put("id", 1);
        when(github.resource(repo, "", deadline)).thenReturn(info);
        assertThatThrownBy(() -> source.read(repo, 2, deadline, json.createObjectNode())).isInstanceOf(ContractException.class);
        var commit = json.createObjectNode().put("sha", "a".repeat(40));
        commit.putObject("commit").putObject("tree").put("sha", "b".repeat(40));
        var tree = json.createObjectNode().put("truncated", true).put("sha", "b".repeat(40));
        var files = tree.putArray("tree");
        when(github.resource(repo, "/commits/HEAD", deadline)).thenReturn(commit);
        when(github.resource(repo, "/git/trees/" + "b".repeat(40) + "?recursive=1", deadline)).thenReturn(tree);
        assertThatThrownBy(() -> source.read(repo, 1, deadline, json.createObjectNode())).isInstanceOf(ContractException.class);
        tree.put("truncated", false);
        assertThatThrownBy(() -> source.read(repo, 1, deadline, json.createObjectNode())).isInstanceOf(ContractException.class);
        for (String file : ProjectSources.REQUIRED) {
            files.addObject().put("path", file).put("type", "blob").put("sha", "c".repeat(40))
                    .put("mode", file.equals("docs/GDD.md") ? "120000" : "100644").put("size", 3);
        }
        assertThatThrownBy(() -> source.read(repo, 1, deadline, json.createObjectNode())).isInstanceOf(ContractException.class);
        verify(github, never()).resource(anyString(), startsWith("/git/blobs/"), any());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_PROJECT_SOURCES_TEST", matches = "true")
    void checksRealInputsWithoutCallingModelsOrCreatingTasks() {
        String repo = System.getenv("PROJECT_GITHUB_REPOSITORY");
        var github = new GitHubIssues(new PublicApiHttp(json), json,
                System.getenv().getOrDefault("PROJECT_GITHUB_TOKEN", ""));
        var snapshot = github.read(repo);
        var source = new ProjectSources(github, json).read(repo, snapshot.repositoryId(), Instant.now().plusSeconds(45), json.createObjectNode().put("code","G02"));
        int maxBytes = 0, maxTokens = 0;
        for (var item : snapshot.issues()) {
            var input = json.createObjectNode().put("number", item.number()).put("revision", 1)
                    .put("round", 0).put("repository", repo);
            input.set("issue", item.content());
            input.putArray("answers");
            input.set("sources", source);
            var messages = ProjectAnalysis.messages(input);
            maxBytes = Math.max(maxBytes, json.valueToTree(messages).toString().getBytes(StandardCharsets.UTF_8).length);
            maxTokens = Math.max(maxTokens, ChatTokens.framing(true) + messages.stream().mapToInt(ChatTokens::message).sum());
        }
        System.out.printf("Project sources base=%s docs=%d issues=%d maxBytes=%d maxInputTokens=%d%n",
                source.path("base").asText(), source.path("documents").size(), snapshot.issues().size(), maxBytes, maxTokens);
        assertThat(snapshot.issues()).isNotEmpty();
        assertThat(maxBytes).isLessThanOrEqualTo(64000);
        assertThat(maxTokens + 3072).isLessThanOrEqualTo(32768);
    }
}
