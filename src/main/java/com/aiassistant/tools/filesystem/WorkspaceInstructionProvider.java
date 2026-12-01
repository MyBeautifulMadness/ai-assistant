package com.aiassistant.tools.filesystem;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.system.InstructionDocument;
import com.aiassistant.contracts.system.InstructionProvider;
import com.aiassistant.contracts.system.SkillDescriptor;
import com.aiassistant.sandbox.WorkspacePaths;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.aiassistant.tools.filesystem.WorkspaceFiles.failure;

@Component
final class WorkspaceInstructionProvider implements InstructionProvider {
    private static final int MAX_DOCUMENT_BYTES = 32 * 1024;
    private static final int MAX_HEADER_BYTES = 8 * 1024;
    private static final int MAX_CHAIN_BYTES = 128 * 1024;
    private static final int MAX_SKILL_ENTRIES = 128;
    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern HEADER = Pattern.compile(
        "\\A(?:\\xEF\\xBB\\xBF)?---[ \\t]*\\r?\\n(.*?)^---[ \\t]*(?:\\r?\\n|\\z)",
        Pattern.DOTALL | Pattern.MULTILINE);

    private final WorkspaceFiles files;
    private final List<String> skillRoots;
    // Access is serialized by WorkspaceFiles. Retain the last explicitly loaded chain for each active task.
    private final Map<UUID, LoadedInstructions> loaded = new HashMap<>();

    WorkspaceInstructionProvider(WorkspacePaths paths, ObjectMapper mapper,
            @Value("${assistant.instructions.skills-directories:.agents/skills}") String skillsDirectories) {
        files = new WorkspaceFiles(paths, mapper.getNodeFactory());
        skillRoots = skillsDirectories.isBlank() ? List.of() : Arrays.stream(skillsDirectories.split(",", -1))
            .map(String::strip).map(WorkspacePaths::relativeSegments).map(WorkspaceInstructionProvider::relative)
            .distinct().toList();
    }

    @Override
    public List<InstructionDocument> resolveAgents(ExecutionContext context) {
        return operate(context, space -> List.copyOf(agents(space, context.getCwd(), 0).values()));
    }

    @Override
    public List<SkillDescriptor> listSkills(ExecutionContext context) {
        return operate(context, space -> List.copyOf(skills(space).values()));
    }

    @Override
    public InstructionDocument loadSkill(String skillName, ExecutionContext context) {
        return operate(context, space -> loadSkill(space, skillName));
    }

    InstructionDocument loadSkill(WorkspaceFiles.Workspace space, String name) throws IOException {
        if (!validName(name)) {
            throw failure(ErrorCode.INVALID_ARGUMENT, "Invalid skill name");
        }
        SkillDescriptor selected = skills(space).get(name);
        if (selected == null) {
            throw failure(ErrorCode.NOT_FOUND, "Skill not found");
        }
        byte[] bytes = space.prefixIfPresent(selected.getPath(), MAX_DOCUMENT_BYTES);
        if (bytes == null) {
            throw failure(ErrorCode.NOT_FOUND, "Skill not found");
        }
        String content = WorkspaceFiles.decodeText(bytes, MAX_DOCUMENT_BYTES);
        descriptor(name, selected.getPath(), readHeader(new ByteArrayInputStream(bytes)));
        return new InstructionDocument(selected.getPath(), content);
    }

    List<InstructionDocument> loadAgents(WorkspaceFiles.Workspace space, String directory) throws IOException {
        var documents = agents(space, directory, 0);
        var context = space.context();
        forgetExpired();
        loaded.put(context.getTaskId(), new LoadedInstructions(context.getOwnerId(), context.getWorkspaceId(),
            context.getDeadline(), Map.copyOf(documents)));
        return List.copyOf(documents.values());
    }

    void requireForMutation(WorkspaceFiles.Workspace space, String target) throws IOException {
        var parts = WorkspacePaths.relativeSegments(target);
        List<String> parent = parts.isEmpty() ? List.of() : parts.subList(0, parts.size() - 1);
        List<String> cwd = WorkspacePaths.relativeSegments(space.context().getCwd());
        int common = 0;
        while (common < parent.size() && common < cwd.size() && parent.get(common).equals(cwd.get(common))) {
            common++;
        }
        var required = agents(space, relative(parent), common + 1);
        if (required.isEmpty()) {
            return;
        }
        var context = space.context();
        forgetExpired();
        var observed = loaded.get(context.getTaskId());
        if (observed == null || !observed.owner().equals(context.getOwnerId())
                || !observed.workspace().equals(context.getWorkspaceId())
                || required.values().stream().anyMatch(document -> !observed.contains(document))) {
            throw failure(ErrorCode.CONFLICT, "Load current instructions for the target directory with load_instructions before changing files");
        }
    }

    private static Map<String, InstructionDocument> agents(WorkspaceFiles.Workspace space, String directory, int first)
            throws IOException {
        List<String> parts = WorkspacePaths.relativeSegments(directory);
        space.requireDirectory(relative(parts));
        Map<String, InstructionDocument> documents = new LinkedHashMap<>();
        int total = 0;
        for (int depth = first; depth <= parts.size(); depth++) {
            String path = relative(parts.subList(0, depth)) + "/AGENTS.md";
            if (depth == 0) {
                path = "AGENTS.md";
            }
            byte[] bytes = space.prefixIfPresent(path, MAX_DOCUMENT_BYTES);
            if (bytes != null) {
                total += bytes.length;
                if (total > MAX_CHAIN_BYTES) {
                    throw failure(ErrorCode.OUTPUT_LIMIT, "Instructions exceed the combined size limit");
                }
                documents.put(path, new InstructionDocument(path, WorkspaceFiles.decodeText(bytes, MAX_DOCUMENT_BYTES)));
            }
        }
        return documents;
    }

    private Map<String, SkillDescriptor> skills(WorkspaceFiles.Workspace space) throws IOException {
        Map<String, SkillDescriptor> found = new TreeMap<>();
        for (String root : skillRoots) {
            for (String name : space.directoriesIfPresent(root, MAX_SKILL_ENTRIES)) {
                if (!validName(name)) {
                    continue;
                }
                String path = (root.equals(".") ? "" : root + "/") + name + "/SKILL.md";
                byte[] prefix = space.readIfPresent(path, WorkspaceInstructionProvider::readHeader);
                if (prefix == null) {
                    continue;
                }
                SkillDescriptor descriptor = descriptor(name, path, prefix);
                if (found.putIfAbsent(name, descriptor) != null) {
                    throw failure(ErrorCode.CONFLICT, "More than one skill has the same name");
                }
            }
        }
        return found;
    }

    private static byte[] readHeader(InputStream input) throws IOException {
        var buffer = new BufferedInputStream(input, 256);
        var header = new ByteArrayOutputStream();
        var line = new ByteArrayOutputStream();
        boolean first = true;
        for (int value; header.size() <= MAX_HEADER_BYTES && (value = buffer.read()) != -1; ) {
            header.write(value);
            line.write(value);
            if (value == '\n') {
                if (!first && line.toString(StandardCharsets.ISO_8859_1).stripTrailing().equals("---")) {
                    break;
                }
                first = false;
                line.reset();
            }
        }
        return header.toByteArray();
    }

    private static SkillDescriptor descriptor(String directory, String path, byte[] prefix) throws IOException {
        // ISO-8859-1 preserves byte offsets, including when a partial Markdown body ends mid-character.
        var header = HEADER.matcher(new String(prefix, StandardCharsets.ISO_8859_1));
        if (!header.find() || header.end() > MAX_HEADER_BYTES) {
            throw failure(ErrorCode.INVALID_ARGUMENT, "SKILL.md must start with a bounded YAML header");
        }
        byte[] headerBytes = Arrays.copyOfRange(prefix, header.start(1), header.end(1));
        String headerText = WorkspaceFiles.decodeText(headerBytes, MAX_HEADER_BYTES);
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setNestingDepthLimit(12);
        try {
            Object value = new Yaml(new SafeConstructor(options)).load(headerText);
            if (value instanceof Map<?, ?> metadata && directory.equals(metadata.get("name"))
                    && metadata.get("description") instanceof String description
                    && !description.isBlank() && description.length() <= 1024) {
                return new SkillDescriptor(directory, description.strip(), path);
            }
        } catch (YAMLException ex) {
            throw failure(ErrorCode.INVALID_ARGUMENT, "Invalid SKILL.md YAML header");
        }
        throw failure(ErrorCode.INVALID_ARGUMENT, "SKILL.md needs a matching name and a description");
    }

    private void forgetExpired() {
        Instant now = Instant.now();
        loaded.values().removeIf(value -> !now.isBefore(value.deadline()));
    }

    private <T> T operate(ExecutionContext context, WorkspaceFiles.Operation<T> action) {
        try {
            return files.operate(context, action);
        } catch (IOException ex) {
            throw new ContractException(WorkspaceFiles.ioError(ex));
        }
    }

    private static boolean validName(String name) {
        return name != null && name.length() <= 64 && NAME.matcher(name).matches();
    }

    private static String relative(List<String> segments) {
        return segments.isEmpty() ? "." : String.join("/", segments);
    }

    private record LoadedInstructions(UUID owner, UUID workspace, Instant deadline,
            Map<String, InstructionDocument> documents) {
        boolean contains(InstructionDocument document) {
            InstructionDocument prior = documents.get(document.getPath());
            return prior != null && prior.getContent().equals(document.getContent());
        }
    }
}
