package com.aiassistant.tools.filesystem;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.contracts.system.InstructionDocument;
import com.aiassistant.contracts.tool.Tool;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.contracts.tool.ToolStatus;
import com.aiassistant.sandbox.WorkspacePaths;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FilesystemToolsTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final UUID owner = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    @TempDir
    Path root;
    private Path workspace;
    private ToolExecutionContext context;
    private FilesystemTools tools;
    private WorkspaceInstructionProvider instructions;

    @BeforeEach
    void setup() throws IOException {
        workspace = Files.createDirectories(root.resolve(owner.toString()).resolve(workspaceId.toString()));
        context = context(owner, Instant.now().plusSeconds(30));
        var paths = new WorkspacePaths(root);
        instructions = new WorkspaceInstructionProvider(paths, mapper, ".agents/skills");
        tools = new FilesystemTools(paths, mapper, instructions);
    }

    @Test
    void exposesExistingToolContractsThroughSpring() {
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
            .withUserConfiguration(WorkspacePaths.class, WorkspaceInstructionProvider.class, FilesystemTools.class)
            .withPropertyValues("assistant.sandbox.workspace-root=" + root)
            .run(application -> assertThat(application.getBeansOfType(Tool.class).values())
                .extracting(tool -> tool.definition().getName())
                .containsExactlyInAnyOrder("read_file", "write_file", "edit_file", "list_directory", "directory_tree",
                    "search_files", "load_instructions", "load_skill"));
    }

    @Test
    void writesUtf8ReadsSelectedLinesAndReplacesOneMatch() throws IOException {
        var initial = path("notes.txt").put("content", "first\r\nПривет\r\nlast\r\n");
        assertThat(success(tools.writeFile(), initial).path("bytesWritten").intValue())
            .isGreaterThan(initial.path("content").textValue().length());
        assertCode(tools.writeFile(), initial, ErrorCode.CONFLICT);

        var range = tools.readFile().execute(path("notes.txt").put("startLine", 2).put("maxLines", 1), context);
        assertThat(range.isTruncated()).isTrue();
        assertThat(range.getData()).isEqualTo(mapper.readTree("""
            {"path":"notes.txt","content":"Привет","startLine":2,"endLine":2,"totalLines":3}
            """));

        assertThat(success(tools.editFile(), path("notes.txt").put("oldText", "Привет").put("newText", "Пока"))
            .path("replacements").intValue()).isEqualTo(1);
        assertThat(Files.readString(workspace.resolve("notes.txt"))).isEqualTo("first\r\nПока\r\nlast\r\n");
        success(tools.writeFile(), path("notes.txt").put("content", "new").put("overwrite", true));
        assertThat(Files.readString(workspace.resolve("notes.txt"))).isEqualTo("new");
    }

    @Test
    void refusesAmbiguousOrMissingEditsAndMissingParents() throws IOException {
        Path target = workspace.resolve("existing.txt");
        Files.writeString(target, "aaa");

        assertCode(tools.editFile(), path("existing.txt").put("oldText", "aa").put("newText", "z"), ErrorCode.CONFLICT);
        assertCode(tools.editFile(), path("existing.txt").put("oldText", "missing").put("newText", "z"), ErrorCode.CONFLICT);
        assertCode(tools.writeFile(), path("missing/new.txt").put("content", "x"), ErrorCode.NOT_FOUND);

        assertThat(Files.readString(target)).isEqualTo("aaa");
    }

    @Test
    void listsImmediateChildrenAndSearchesByLiteralFileName() throws IOException {
        Files.createDirectories(workspace.resolve("sub/deep"));
        Files.writeString(workspace.resolve("ROOT.txt"), "x");
        Files.writeString(workspace.resolve("sub/deep/report[1].txt"), "y");

        var list = tools.listDirectory().execute(path("."), context);
        assertThat(list.isTruncated()).isFalse();
        assertThat(list.getData().path("entries")).isEqualTo(mapper.readTree("""
            [{"path":"ROOT.txt","name":"ROOT.txt","type":"file"},{"path":"sub","name":"sub","type":"directory"}]
            """));
        var tree = tools.directoryTree().execute(path(".").put("maxDepth", 1), context);
        assertThat(tree.isTruncated()).isTrue();
        assertThat(tree.getData().at("/entries/1/depth").intValue()).isEqualTo(1);
        assertThat(success(tools.searchFiles(), path(".").put("query", "PORT[1]")).path("matches"))
            .isEqualTo(mapper.readTree("""
                [{"path":"sub/deep/report[1].txt"}]
                """));
    }

    @Test
    void limitsLargeResultsAndRejectsBinaryFiles() throws IOException {
        Files.writeString(workspace.resolve("long.txt"), "a".repeat(20_000));
        var read = tools.readFile().execute(path("long.txt"), context);
        assertThat(read.isTruncated()).isTrue();
        assertThat(read.getData().path("content").textValue()).hasSize(16 * 1024);
        Files.write(workspace.resolve("binary.dat"), new byte[] { (byte) 0xff });
        assertCode(tools.readFile(), path("binary.dat"), ErrorCode.INVALID_ARGUMENT);
        for (int index = 0; index < 260; index++) {
            Files.createFile(workspace.resolve("entry-" + index));
        }
        var list = tools.listDirectory().execute(path("."), context);
        assertThat(list.isTruncated()).isTrue();
        assertThat(list.getData().path("entries").size()).isEqualTo(256);
    }

    @ParameterizedTest
    @ValueSource(strings = {"../outside.txt", "nested/../../outside.txt", "/etc/hosts", "C:relative", "C:\\Windows", "\\\\host\\share"})
    void rejectsOutsidePathsEvenForNewFiles(String name) {
        assertCode(tools.readFile(), path(name), ErrorCode.ACCESS_DENIED);
        assertCode(tools.writeFile(), path(name).put("content", "text"), ErrorCode.ACCESS_DENIED);
    }

    @Test
    void rejectsLinkedFilesAndDirectoriesWithoutChangingTheirTarget() throws IOException {
        Path outside = Files.createDirectory(root.resolve("outside"));
        Path protectedFile = Files.writeString(outside.resolve("secret.txt"), "unchanged");
        try {
            Files.createSymbolicLink(workspace.resolve("linked-dir"), outside);
            Files.createSymbolicLink(workspace.resolve("linked.txt"), protectedFile);
        } catch (UnsupportedOperationException | IOException ex) {
            assumeTrue(false, "Host does not allow symbolic links");
        }

        assertCode(tools.readFile(), path("linked.txt"), ErrorCode.ACCESS_DENIED);
        assertCode(tools.writeFile(), path("linked.txt").put("content", "change").put("overwrite", true), ErrorCode.ACCESS_DENIED);
        assertCode(tools.writeFile(), path("linked-dir/new.txt").put("content", "text"), ErrorCode.ACCESS_DENIED);
        assertThat(success(tools.directoryTree(), path(".")).path("entries")).isEmpty();
        assertThat(Files.readString(protectedFile)).isEqualTo("unchanged");
        assertThat(outside.resolve("new.txt")).doesNotExist();

        Files.createSymbolicLink(workspace.resolve("AGENTS.md"), protectedFile);
        assertCode(tools.loadInstructions(), path("."), ErrorCode.ACCESS_DENIED);
        Path skill = Files.createDirectories(workspace.resolve(".agents/skills/linked"));
        Files.createSymbolicLink(skill.resolve("SKILL.md"), protectedFile);
        assertCode(tools.loadSkill(), mapper.createObjectNode().put("name", "linked"), ErrorCode.ACCESS_DENIED);
    }

    @Test
    void rejectsUntrustedArgumentsWrongOwnerAndExpiredTask() {
        assertCode(tools.readFile(), path(".").put("startLine", "1"), ErrorCode.INVALID_ARGUMENT);
        assertCode(tools.writeFile(), path("x").put("content", "x").put("workspaceId", workspaceId.toString()), ErrorCode.INVALID_ARGUMENT);
        var wrongOwner = tools.listDirectory().execute(path("."), context(UUID.randomUUID(), Instant.now().plusSeconds(20)));
        assertThat(wrongOwner.getError().getCode()).isEqualTo(ErrorCode.ACCESS_DENIED);
        var expired = assertThrows(ContractException.class, () ->
            tools.listDirectory().execute(path("."), context(owner, Instant.EPOCH)));
        assertThat(expired.getError().getCode()).isEqualTo(ErrorCode.DEADLINE_EXCEEDED);
    }

    @Test
    void loadsAgentsInOrderAndRequiresCurrentRulesBeforeChangingAnotherDirectory() throws IOException {
        Files.writeString(root.resolve("AGENTS.md"), "Outside workspace");
        Files.writeString(workspace.resolve("AGENTS.md"), "Root rules");
        Path branch = Files.createDirectories(workspace.resolve("module/deep"));
        Files.writeString(workspace.resolve("module/AGENTS.md"), "Module rules");
        Path deepRules = Files.writeString(branch.resolve("AGENTS.md"), "Deep rules");
        ExecutionContext previous = context.getExecution();
        ExecutionContext nested = new ExecutionContext(previous.getOwnerId(), previous.getConversationId(),
            previous.getTaskId(), previous.getTraceId(), previous.getWorkspaceId(), "module/deep", previous.getDeadline());

        assertThat(instructions.resolveAgents(nested)).extracting(InstructionDocument::getContent)
            .containsExactly("Root rules", "Module rules", "Deep rules");

        ObjectNode write = path("module/deep/note.txt").put("content", "first");
        assertCode(tools.writeFile(), write, ErrorCode.CONFLICT);
        assertThat(branch.resolve("note.txt")).doesNotExist();
        assertThat(success(tools.loadInstructions(), path("module/deep")).path("documents").size()).isEqualTo(3);
        success(tools.writeFile(), write);

        ObjectNode edit = path("module/deep/note.txt").put("oldText", "first").put("newText", "second");
        Files.writeString(deepRules, "Changed rules");
        assertCode(tools.editFile(), edit, ErrorCode.CONFLICT);
        success(tools.loadInstructions(), path("module/deep"));
        success(tools.editFile(), edit);
        assertThat(Files.readString(branch.resolve("note.txt"))).isEqualTo("second");
    }

    @Test
    void listsOnlySkillMetadataAndLoadsTheRequestedFileByName() throws IOException {
        Path notes = Files.createDirectories(workspace.resolve(".agents/skills/notes"));
        Path big = Files.createDirectories(workspace.resolve(".agents/skills/big"));
        String skill = "---\nname: notes\ndescription: >-\n  Organize workspace\n  notes.\n---\n# Note-taking\n";
        Files.writeString(notes.resolve("SKILL.md"), skill);
        Files.writeString(big.resolve("SKILL.md"), "---\nname: big\ndescription: Large skill\n---\n" + "x".repeat(90_000));

        var catalog = instructions.listSkills(context.getExecution());
        assertThat(catalog).extracting(item -> item.getName()).containsExactly("big", "notes");
        assertThat(catalog.getLast().getDescription()).isEqualTo("Organize workspace notes.");
        assertThat(success(tools.loadSkill(), mapper.createObjectNode().put("name", "notes")).path("content").textValue())
            .isEqualTo(skill);
        assertCode(tools.loadSkill(), mapper.createObjectNode().put("name", "big"), ErrorCode.OUTPUT_LIMIT);
        assertCode(tools.loadSkill(), mapper.createObjectNode().put("name", "../notes"), ErrorCode.INVALID_ARGUMENT);
    }

    @Test
    void rejectsDuplicateSkillsAcrossCataloguesAndInvalidHeaders() throws IOException {
        Path main = Files.createDirectories(workspace.resolve(".agents/skills/notes"));
        Path other = Files.createDirectories(workspace.resolve("extra/notes"));
        String header = "---\nname: notes\ndescription: Good\n---\n";
        Path mainFile = Files.writeString(main.resolve("SKILL.md"), header);
        Files.writeString(other.resolve("SKILL.md"), header);
        var provider = new WorkspaceInstructionProvider(new WorkspacePaths(root), mapper, ".agents/skills,extra");
        var duplicate = assertThrows(ContractException.class, () -> provider.listSkills(context.getExecution()));
        assertThat(duplicate.getError().getCode()).isEqualTo(ErrorCode.CONFLICT);
        Files.writeString(mainFile, "---\nname: notes\nname: notes\ndescription: Bad\n---\n");
        var broken = assertThrows(ContractException.class, () -> instructions.listSkills(context.getExecution()));
        assertThat(broken.getError().getCode()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
    }

    private ToolExecutionContext context(UUID ownerId, Instant deadline) {
        var execution = new ExecutionContext(ownerId, UUID.randomUUID(), UUID.randomUUID(), "1".repeat(32),
            workspaceId, ".", deadline);
        return new ToolExecutionContext(execution, "local-call", UUID.randomUUID());
    }

    private ObjectNode path(String name) {
        return mapper.createObjectNode().put("path", name);
    }

    private JsonNode success(Tool tool, JsonNode args) {
        ToolResult result = tool.execute(args, context);
        assertThat(result.getError()).isNull();
        assertThat(result.getStatus()).isEqualTo(ToolStatus.SUCCESS);
        return result.getData();
    }

    private void assertCode(Tool tool, JsonNode args, ErrorCode code) {
        ToolResult result = tool.execute(args, context);
        assertThat(result.getStatus()).isEqualTo(ToolStatus.ERROR);
        assertThat(result.getError().getCode()).isEqualTo(code);
    }
}
