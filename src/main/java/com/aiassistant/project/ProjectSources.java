package com.aiassistant.project;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.TreeMap;

import static com.aiassistant.integrations.PublicApiHttp.invalidResponse;

/** Resolve HEAD once. Fetch only regular, explicitly selected documents by Git blob ID. */
@Component
class ProjectSources {
    static final List<String> REQUIRED = List.of("AGENTS.md", "docs/GDD.md", "docs/ARCHITECTURE.md",
            "docs/ROADMAP.md", "docs/decisions/0001-prototype.md");
    private static final List<String> OPTIONAL = List.of("game/AGENTS.md", "tests/AGENTS.md");
    private final GitHubIssues github;
    private final ObjectMapper json;

    ProjectSources(GitHubIssues github, ObjectMapper json) {
        this.github = github;
        this.json = json;
    }

    static final String REVIEW_SKILL = ".agents/skills/code-review/SKILL.md";

    static List<String> skills(JsonNode issue) {
        var selected = new java.util.ArrayList<>(List.of(".agents/skills/testing/SKILL.md", REVIEW_SKILL));
        String title = issue.path("title").asText();
        String code = issue.path("code").asText();
        if (code.matches("G[0-9]+") || title.matches("(?iu).*(годот|godot|сборк|клиент|сцен|игр|C#|поле|бо[йя]).*")) {
            selected.add(".agents/skills/godot-development/SKILL.md");
        }
        if (code.matches("G(0[2-9]|1[0-2])") ||
                title.matches("(?iu).*(бо[йя]|механик|морал|очеред|перемещ|фланг|поле|атак|урон|навык).*")) {
            selected.add(".agents/skills/game-design/SKILL.md");
        }
        return selected;
    }

    ObjectNode read(String repo, long expectedId, Instant deadline, JsonNode issue) {
        return read(repo,expectedId,deadline,skills(issue),false);
    }

    ObjectNode backlog(String repo,long expectedId,Instant deadline) {
        return read(repo,expectedId,deadline,List.of(),true);
    }

    private ObjectNode read(String repo,long expectedId,Instant deadline,List<String> selected,boolean discovery) {
        var metadata = github.resource(repo, "", deadline);
        if (!repo.equalsIgnoreCase(metadata.path("full_name").asText())
                || metadata.path("id").asLong(-1) != expectedId) throw invalidResponse();
        var commit = github.resource(repo, "/commits/HEAD", deadline);
        String base = sha(commit.path("sha"));
        String tree = sha(commit.at("/commit/tree/sha"));
        var listing = github.resource(repo, "/git/trees/" + tree + "?recursive=1", deadline);
        if (!tree.equals(listing.path("sha").asText()) || listing.path("truncated").asBoolean(true)
                || !listing.path("tree").isArray()) throw invalidResponse();
        var result = json.createObjectNode().put("base", base);
        var files = new TreeMap<String, JsonNode>();
        var paths = result.putArray("codePaths");
        int size = 0, skillBytes = 0, sampled = 0;
        for (var entry : listing.path("tree")) {
            String name = entry.path("path").asText();
            boolean regular = "blob".equals(entry.path("type").asText()) && "100644".equals(entry.path("mode").asText());
            if (REQUIRED.contains(name) || OPTIONAL.contains(name) || selected.contains(name)) {
                int bytes = entry.path("size").asInt(-1);
                boolean skill = selected.contains(name);
                if (!regular || bytes <= 0 || bytes > (skill ? Math.min(4096, 12000 - skillBytes) : 44000 - size)
                        || files.put(name, entry) != null) {
                    throw invalidResponse();
                }
                if (skill) skillBytes += bytes;
                else size += bytes;
            } else if (regular && name.matches("(game|tests)/[a-zA-Z0-9_./-]{1,120}\\.(cs|tscn|csproj|godot|gd)")) {
                if (paths.size() < 60) paths.add(name);
                else result.put("codePathsTruncated", true);
                if (discovery && sampled<6 && name.endsWith(".cs") && entry.path("size").asInt(-1)>0
                        && entry.path("size").asInt()<=24000 && !name.contains("..")) {
                    files.put(name,entry);
                    sampled++;
                }
            }
        }
        if (!files.keySet().containsAll(REQUIRED)) throw invalidResponse();
        var documents = result.putObject("documents");
        var skills = result.putObject("skills");
        var missing = result.putArray("missingSkills");
        for (String path : selected) if (!files.containsKey(path)) missing.add(path);
        for (var file : files.entrySet()) {
            String id = sha(file.getValue().path("sha"));
            var data = github.resource(repo, "/git/blobs/" + id, deadline);
            if (!id.equals(data.path("sha").asText()) || !"base64".equals(data.path("encoding").asText())) {
                throw invalidResponse();
            }
            try {
                String encoded = data.path("content").asText().replace("\n", "").replace("\r", "");
                byte[] bytes = Base64.getDecoder().decode(encoded);
                if (bytes.length != file.getValue().path("size").asInt()) throw invalidResponse();
                String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                if (text.isBlank() || text.indexOf(0) >= 0) throw invalidResponse();
                if (discovery && file.getKey().endsWith(".cs")) {
                    var hints=text.lines().map(String::strip).filter(line->line.length()<=180
                            && line.matches("(?i).*\\b(TODO|FIXME|NotImplementedException)\\b.*")
                            && DevlogReport.safe(repo,line)).limit(3).toList();
                    if (!hints.isEmpty()) documents.put(file.getKey(),String.join("\n",hints));
                } else (selected.contains(file.getKey()) ? skills : documents).put(file.getKey(), text);
            } catch (IllegalArgumentException | CharacterCodingException ex) {
                throw invalidResponse();
            }
        }
        return result;
    }

    private static String sha(JsonNode node) {
        if (!node.asText().matches("[0-9a-f]{40}")) throw invalidResponse();
        return node.asText();
    }
}
