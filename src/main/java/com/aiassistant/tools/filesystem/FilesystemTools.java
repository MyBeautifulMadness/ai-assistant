package com.aiassistant.tools.filesystem;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.tool.Tool;
import com.aiassistant.contracts.tool.ToolDefinition;
import com.aiassistant.contracts.tool.ToolExecutionContext;
import com.aiassistant.contracts.tool.ToolResult;
import com.aiassistant.contracts.tool.ToolStatus;
import com.aiassistant.sandbox.WorkspacePaths;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

import static com.aiassistant.tools.filesystem.WorkspaceFiles.failure;

@Configuration(proxyBeanMethods = false)
public class FilesystemTools {
    private static final int DEFAULT_MAX_LINES = 100;
    private static final int DEFAULT_TREE_DEPTH = 3;
    private final JsonNodeFactory json;
    private final WorkspaceFiles files;
    private final WorkspaceInstructionProvider instructions;

    FilesystemTools(WorkspacePaths paths, ObjectMapper mapper, WorkspaceInstructionProvider instructions) {
        this.json = mapper.getNodeFactory();
        this.files = new WorkspaceFiles(paths, json);
        this.instructions = instructions;
    }

    @Bean
    Tool readFile() {
        return tool("read_file", "Read numbered UTF-8 lines from a workspace file", (space, args) ->
            files.read(space, args.get("path").textValue(), args.path("startLine").asInt(1),
                args.path("maxLines").asInt(DEFAULT_MAX_LINES)),
            required("path", "string"), optional("startLine", "integer"), optional("maxLines", "integer"));
    }

    @Bean
    Tool writeFile() {
        return tool("write_file", "Write UTF-8 text to a workspace file with an existing parent directory", (space, args) -> {
            String path = args.get("path").textValue();
            instructions.requireForMutation(space, path);
            return files.write(space, path, args.get("content").textValue(), args.path("overwrite").asBoolean(false));
        },
            required("path", "string"), required("content", "string"), optional("overwrite", "boolean"));
    }

    @Bean
    Tool editFile() {
        return tool("edit_file", "Replace exactly one literal occurrence in a workspace file", (space, args) -> {
            String path = args.get("path").textValue();
            instructions.requireForMutation(space, path);
            return files.edit(space, path, args.get("oldText").textValue(), args.get("newText").textValue());
        },
            required("path", "string"), required("oldText", "string"), required("newText", "string"));
    }

    @Bean
    Tool listDirectory() {
        return tool("list_directory", "List the immediate files and directories of a workspace directory", (space, args) ->
            files.list(space, args.get("path").textValue(), 1, false, null), required("path", "string"));
    }

    @Bean
    Tool directoryTree() {
        return tool("directory_tree", "List workspace descendants up to a specified depth", (space, args) ->
            files.list(space, args.get("path").textValue(), args.path("maxDepth").asInt(DEFAULT_TREE_DEPTH), true, null),
            required("path", "string"), new Field("maxDepth", "integer", false, WorkspaceFiles.MAX_DEPTH));
    }

    @Bean
    Tool searchFiles() {
        return tool("search_files", "Find workspace files by a case-insensitive literal part of the file name", (space, args) ->
            files.list(space, args.get("path").textValue(), WorkspaceFiles.MAX_DEPTH, false, args.get("query").textValue()),
            required("path", "string"), required("query", "string"));
    }

    @Bean
    Tool loadInstructions() {
        return tool("load_instructions", "Load AGENTS.md rules for a workspace directory", (space, args) -> {
            var data = json.objectNode();
            var documents = data.putArray("documents");
            instructions.loadAgents(space, args.get("path").textValue()).forEach(document ->
                documents.addObject().put("path", document.getPath()).put("content", document.getContent()));
            return new WorkspaceFiles.Result(data, false);
        }, required("path", "string"));
    }

    @Bean
    Tool loadSkill() {
        return tool("load_skill", "Load the full SKILL.md for a skill by name", (space, args) -> {
            var document = instructions.loadSkill(space, args.get("name").textValue());
            return new WorkspaceFiles.Result(
                json.objectNode().put("path", document.getPath()).put("content", document.getContent()), false);
        }, required("name", "string"));
    }

    private Tool tool(String name, String description, FileAction action, Field... fields) {
        var schema = json.objectNode().put("type", "object").put("additionalProperties", false);
        var properties = schema.putObject("properties");
        var required = schema.putArray("required");
        Set<String> keys = new HashSet<>();
        for (Field field : fields) {
            keys.add(field.name());
            var property = properties.putObject(field.name()).put("type", field.type());
            if (field.required()) {
                required.add(field.name());
            }
            if (field.type().equals("integer")) {
                property.put("minimum", 1).put("maximum", field.maximum());
            }
        }
        ToolDefinition definition = new ToolDefinition(name, description, schema);
        return new Tool() {
            @Override
            public ToolDefinition definition() {
                return definition;
            }

            @Override
            public ToolResult execute(JsonNode arguments, ToolExecutionContext context) {
                try {
                    validate(arguments, keys, fields);
                    var result = files.operate(context.getExecution(), space -> action.run(space, arguments));
                    return new ToolResult(ToolStatus.SUCCESS, result.data(), null, result.truncated());
                } catch (ContractException ex) {
                    ErrorCode code = ex.getError().getCode();
                    if (code == ErrorCode.DEADLINE_EXCEEDED || code == ErrorCode.INTERRUPTED) {
                        throw ex;
                    }
                    return error(ex.getError());
                } catch (IOException ex) {
                    return error(WorkspaceFiles.ioError(ex));
                } catch (SecurityException ex) {
                    return error(new ErrorInfo(ErrorCode.ACCESS_DENIED, "Unable to access workspace path", false));
                } catch (UnsupportedOperationException ex) {
                    return error(new ErrorInfo(ErrorCode.TOOL_FAILED, "Workspace filesystem does not support the operation", false));
                }
            }
        };
    }

    private static void validate(JsonNode args, Set<String> keys, Field[] fields) {
        if (args == null || !args.isObject()) {
            throw failure(ErrorCode.INVALID_ARGUMENT, "Arguments must be a JSON object");
        }
        var names = args.fieldNames();
        while (names.hasNext()) {
            if (!keys.contains(names.next())) {
                throw failure(ErrorCode.INVALID_ARGUMENT, "Unknown filesystem argument");
            }
        }
        for (Field field : fields) {
            JsonNode value = args.get(field.name());
            if (value == null && !field.required()) {
                continue;
            }
            boolean valid = value != null && switch (field.type()) {
                case "string" -> value.isTextual();
                case "boolean" -> value.isBoolean();
                case "integer" -> value.isIntegralNumber() && value.canConvertToInt()
                    && value.intValue() >= 1 && value.intValue() <= field.maximum();
                default -> false;
            };
            if (!valid) {
                throw failure(ErrorCode.INVALID_ARGUMENT, "Invalid argument: " + field.name());
            }
        }
        if (args.has("query") && args.get("query").textValue().isBlank()) {
            throw failure(ErrorCode.INVALID_ARGUMENT, "Search query must not be empty");
        }
    }

    private static ToolResult error(ErrorInfo info) {
        return new ToolResult(ToolStatus.ERROR, null, info, false);
    }

    private static Field required(String name, String type) {
        return new Field(name, type, true, Integer.MAX_VALUE);
    }

    private static Field optional(String name, String type) {
        return new Field(name, type, false, Integer.MAX_VALUE);
    }

    private record Field(String name, String type, boolean required, int maximum) {}

    private interface FileAction {
        WorkspaceFiles.Result run(WorkspaceFiles.Workspace space, JsonNode arguments) throws IOException;
    }
}
