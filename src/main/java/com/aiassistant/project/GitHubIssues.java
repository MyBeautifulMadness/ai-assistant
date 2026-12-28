package com.aiassistant.project;

import com.aiassistant.integrations.PublicApiHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static com.aiassistant.integrations.PublicApiHttp.invalidResponse;

/** Reads only a configured repository. Never follow URLs supplied in issue fields or Markdown. */
@Component
class GitHubIssues {
    private static final Pattern CODE = Pattern.compile("^\\[(G[0-9]+)]\\s+");
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.+)$");
    private static final Pattern ITEM = Pattern.compile("^\\s*[-*+]\\s+\\[([ xX])]\\s+(.+)$");
    private final PublicApiHttp http;
    private final ObjectMapper json;
    private final URI endpoint;
    private final Map<String, String> headers;
    private final int pageSize;

    @Autowired
    GitHubIssues(PublicApiHttp http, ObjectMapper json, @Value("${assistant.project.github-token:}") String token) {
        this(http, json, token, URI.create("https://api.github.com"), 50);
    }

    GitHubIssues(PublicApiHttp http, ObjectMapper json, String token, URI endpoint, int pageSize) {
        this.http = http;
        this.json = json;
        this.endpoint = endpoint;
        this.pageSize = pageSize;
        var values = new HashMap<>(Map.of("Accept", "application/vnd.github+json",
                "X-GitHub-Api-Version", "2022-11-28", "User-Agent", "ai-assistant-project"));
        if (!token.isBlank()) values.put("Authorization", "Bearer " + token.strip());
        headers = Map.copyOf(values);
    }

    record Snapshot(long repositoryId, List<Issue> issues) {}
    record Issue(int number, long id, Instant updatedAt, ObjectNode content) {}

    JsonNode resource(String repo, String path, Instant deadline) {
        if (!validRepository(repo)) throw new IllegalArgumentException("Invalid GitHub repository");
        return http.get(endpoint.resolve("/repos/" + repo + path), headers, deadline);
    }

    Snapshot read(String repo) {
        if (!validRepository(repo)) throw new IllegalArgumentException("Invalid GitHub repository");
        Instant deadline = Instant.now().plusSeconds(90);
        String root = "/repos/" + repo;
        JsonNode project = http.get(endpoint.resolve(root), headers, deadline);
        if (!repo.equalsIgnoreCase(text(project, "full_name")) || !project.path("has_issues").asBoolean(false)) {
            throw invalidResponse();
        }
        var items = new TreeMap<Integer, JsonNode>();
        var ids = new HashSet<Long>();
        for (var item : pages(root + "/issues?state=all&sort=created&direction=asc", deadline)) {
            if (item.has("pull_request")) continue;
            int number = number(item, "number");
            if (!sameRepository(item, root) || items.put(number, item) != null || !ids.add(id(item))) {
                throw invalidResponse();
            }
        }
        var results = new ArrayList<Issue>();
        for (var entry : items.entrySet()) {
            int number = entry.getKey();
            var item = entry.getValue();
            var blockers = new TreeSet<Integer>();
            var count = item.path("issue_dependencies_summary").path("total_blocked_by");
            if (!count.isMissingNode() && (!count.isIntegralNumber() || !count.canConvertToInt() || count.asInt() < 0)) {
                throw invalidResponse();
            }
            if (count.asInt(-1) != 0) {
                for (var blocker : pages(root + "/issues/" + number + "/dependencies/blocked_by", deadline)) {
                    int prerequisite = number(blocker, "number");
                    if (!sameRepository(blocker, root) || prerequisite == number || !items.containsKey(prerequisite)
                            || id(items.get(prerequisite)) != id(blocker) || !blockers.add(prerequisite)) {
                        throw invalidResponse();
                    }
                }
                if (!count.isMissingNode() && count.asInt() != blockers.size()) throw invalidResponse();
            }
            try {
                results.add(new Issue(number, id(item), Instant.parse(text(item, "updated_at")), content(item, blockers)));
            } catch (DateTimeParseException e) {
                throw invalidResponse();
            }
        }
        return new Snapshot(id(project), List.copyOf(results));
    }

    private List<JsonNode> pages(String path, Instant deadline) {
        var result = new ArrayList<JsonNode>();
        for (int page = 1; page <= 50; page++) {
            var uri = endpoint.resolve(path + (path.contains("?") ? "&" : "?") + "per_page=" + pageSize + "&page=" + page);
            var batch = http.get(uri, headers, deadline);
            if (batch == null || !batch.isArray() || batch.size() > pageSize) throw invalidResponse();
            batch.forEach(result::add);
            if (batch.size() < pageSize) return result;
        }
        throw invalidResponse(); // never publish a truncated snapshot
    }

    private ObjectNode content(JsonNode item, TreeSet<Integer> blockers) {
        var labels = new TreeSet<String>();
        if (!item.path("labels").isArray() || !item.has("milestone") || !item.has("body")) throw invalidResponse();
        item.path("labels").forEach(label -> labels.add(text(label, "name")));
        String state = text(item, "state");
        if (!state.equals("open") && !state.equals("closed")) throw invalidResponse();
        String title = text(item, "title");
        String body = item.path("body").isNull() ? "" : item.path("body").textValue();
        if (body == null) throw invalidResponse();
        body = body.replace("\r\n", "\n");
        var code = CODE.matcher(title);
        var data = json.createObjectNode().put("title", title).put("body", body).put("state", state)
                .put("stateReason", item.path("state_reason").textValue())
                .put("code", code.find() ? code.group(1) : null);
        data.set("labels", json.valueToTree(labels));
        data.set("blockedBy", json.valueToTree(blockers));
        for (String field : List.of("priority", "area")) {
            var matches = labels.stream().filter(s -> s.startsWith(field + ":")).toList();
            data.put(field, matches.size() == 1 ? matches.getFirst().substring(field.length() + 1) : null);
        }
        var milestone = item.path("milestone");
        if (!milestone.isNull()) {
            data.putObject("milestone").put("number", number(milestone, "number")).put("title", text(milestone, "title"));
        }
        var criteria = data.putArray("criteria");
        boolean active = false;
        String fence = null;
        for (String line : body.lines().toList()) {
            var stripped = line.strip();
            if (fence != null) {
                if (stripped.startsWith(fence)) fence = null;
                continue;
            }
            if (stripped.startsWith("~~~") || stripped.startsWith("```")) {
                fence = stripped.substring(0, 3);
                continue;
            }
            var heading = HEADING.matcher(stripped);
            if (heading.matches()) active = heading.group(1).equalsIgnoreCase("Критерии готовности");
            var check = ITEM.matcher(stripped);
            if (active && check.matches()) {
                criteria.addObject().put("checked", !check.group(1).isBlank()).put("text", check.group(2));
            }
        }
        return data;
    }

    static boolean validRepository(String value) {
        return value.matches("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
                && !value.endsWith("/.") && !value.endsWith("/..");
    }

    private boolean sameRepository(JsonNode item, String root) {
        return endpoint.resolve(root).toString().equalsIgnoreCase(text(item, "repository_url"));
    }

    private static String text(JsonNode item, String key) {
        if (item == null || !item.path(key).isTextual() || item.path(key).asText().isBlank()) throw invalidResponse();
        return item.path(key).asText();
    }

    private static int number(JsonNode node, String key) {
        var value = node.path(key);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < 1) throw invalidResponse();
        return value.asInt();
    }

    private static long id(JsonNode node) {
        var id = node.path("id");
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.asLong() < 1) throw invalidResponse();
        return id.asLong();
    }
}
