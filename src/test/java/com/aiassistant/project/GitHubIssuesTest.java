package com.aiassistant.project;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.integrations.PublicApiHttp;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.*;

class GitHubIssuesTest {
    private static final String REPO = "team/game";
    private static final String ROOT = "/repos/" + REPO;
    private static final String ISSUES = ROOT + "/issues?state=all&sort=created&direction=asc&per_page=2&page=";
    private static final String DEPS = ROOT + "/issues/3/dependencies/blocked_by?per_page=2&page=";
    private final Map<String, String> replies = new ConcurrentHashMap<>();
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;
    private GitHubIssues client;
    private URI base;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String body = replies.get(exchange.getRequestURI().toString());
                int code = body == null ? 404 : body.equals("rate-limit") ? 429 : 200;
                if (!exchange.getRequestMethod().equals("GET")
                        || !"Bearer fake".equals(exchange.getRequestHeaders().getFirst("Authorization"))) code = 403;
                byte[] bytes = String.valueOf(body).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(code, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        client = new GitHubIssues(new PublicApiHttp(json), json, "fake", base, 2);
        replies.put(ROOT, "{\"full_name\":\"team/game\",\"id\":6500000000,\"has_issues\":true}");
    }

    @AfterEach
    void stop() { server.stop(0); }

    private ObjectNode issue(int number, int blockers) {
        var item = json.createObjectNode().put("number", number).put("id", 7300000000L + number)
                .put("repository_url", base + ROOT).put("title", "[G03] Очередь").putNull("body")
                .put("updated_at", "2026-12-27T09:00:00Z").put("state", "open").putNull("milestone");
        item.putArray("labels");
        item.putObject("issue_dependencies_summary").put("total_blocked_by", blockers);
        return item;
    }

    @Test
    void readsAllPagesExcludesPullRequestsAndUsesActualBlockers() {
        var closed = issue(1, 0).put("state", "closed").put("state_reason", "not_planned");
        var task = issue(3, 2).put("body", """
                ## Зависимости
                #99
                ## Критерии готовности
                - [ ] Смена хода
                ~~~
                - [ ] Внутри примера
                ~~~
                - [x] Приказ проверен
                ## Далее
                - [ ] Не критерий
                """);
        task.putObject("milestone").put("number", 1).put("title", "v0.1");
        var labels = task.putArray("labels");
        for (String name : new String[]{"status:approved", "priority:P0", "area:rules"}) {
            labels.addObject().put("name", name);
        }
        replies.put(ISSUES + 1, "[" + closed + ",{\"pull_request\":{}}]");
        replies.put(ISSUES + 2, "[" + issue(2, 0) + "," + task + "]");
        replies.put(ISSUES + 3, "[]");
        replies.put(DEPS + 1, "[" + issue(2, 0) + "," + closed + "]");
        replies.put(DEPS + 2, "[]");
        var snapshot = client.read(REPO);
        assertThat(snapshot.repositoryId()).isEqualTo(6500000000L);
        assertThat(snapshot.issues()).extracting(GitHubIssues.Issue::number).containsExactly(1, 2, 3);
        assertThat(snapshot.issues().getFirst().content().path("stateReason").asText()).isEqualTo("not_planned");
        var data = snapshot.issues().getLast().content();
        assertThat(data.path("blockedBy").toString()).isEqualTo("[1,2]");
        assertThat(data.path("code").asText()).isEqualTo("G03");
        assertThat(data.path("priority").asText()).isEqualTo("P0");
        assertThat(data.path("area").asText()).isEqualTo("rules");
        assertThat(data.at("/milestone/title").asText()).isEqualTo("v0.1");
        assertThat(data.path("criteria").size()).isEqualTo(2);
        assertThat(data.at("/criteria/0/text").asText()).isEqualTo("Смена хода");
        assertThat(data.at("/criteria/1/checked").asBoolean()).isTrue();
    }

    @Test
    void refusesMissingOrForeignDependenciesAndRateLimits() {
        replies.put(ISSUES + 1, "[" + issue(1, 0) + "," + issue(3, 1) + "]");
        replies.put(ISSUES + 2, "[]");
        replies.put(DEPS + 1, "[]");
        assertThatThrownBy(() -> client.read(REPO)).isInstanceOf(ContractException.class);
        replies.put(DEPS + 1, "[" + issue(1, 0).put("repository_url", base + "/repos/team/other") + "]");
        assertThatThrownBy(() -> client.read(REPO)).isInstanceOf(ContractException.class);
        replies.put(DEPS + 1, "rate-limit");
        assertThatThrownBy(() -> client.read(REPO)).isInstanceOfSatisfying(ContractException.class,
                e -> assertThat(e.getError().getCode()).isEqualTo(ErrorCode.RATE_LIMITED));
    }

    @Test
    void rejectsUntrustedRepositoryPathsAndIncompletePages() {
        for (String path : new String[]{"team/..", "../team", "team/project?other", "https://example.org/a", "a/b/c"}) {
            assertThatThrownBy(() -> client.read(path)).isInstanceOf(IllegalArgumentException.class);
        }
        replies.put(ISSUES + 1, "[" + issue(1, 0) + "," + issue(1, 0) + "]");
        replies.put(ISSUES + 2, "[]");
        assertThatThrownBy(() -> client.read(REPO)).isInstanceOf(ContractException.class);
        replies.put(ISSUES + 1, "[" + issue(1, 0) + "," + issue(2, 0) + "]");
        replies.put(ISSUES + 2, "{}");
        assertThatThrownBy(() -> client.read(REPO)).isInstanceOf(ContractException.class);
    }
}
