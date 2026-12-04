package com.aiassistant.tools.filesystem;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.ExecutionContext;
import com.aiassistant.sandbox.WorkspacePaths;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

final class WorkspaceFiles {
    static final int MAX_DEPTH = 16;
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_LINES = 1000;
    private static final int MAX_READ_CHARS = 16 * 1024;
    private static final int MAX_ENTRIES = 256;
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;

    private final WorkspacePaths paths;
    private final JsonNodeFactory json;

    WorkspaceFiles(WorkspacePaths paths, JsonNodeFactory json) {
        this.paths = paths;
        this.json = json;
    }

    Result read(Workspace space, String path, int start, int maxLines) throws IOException {
        Checked file = space.resolve(path, false);
        List<String> lines = readText(file).lines().toList();
        int from = Math.min(start - 1, lines.size());
        int to = from + Math.min(Math.min(maxLines, MAX_LINES), lines.size() - from);
        StringBuilder content = new StringBuilder();
        int next = from;
        for (; next < to; next++) {
            String line = lines.get(next);
            int separator = next == from ? 0 : 1;
            int room = MAX_READ_CHARS - content.length() - separator;
            if (line.length() > room) {
                if (next == from) {
                    int end = Character.isHighSurrogate(line.charAt(room - 1)) ? room - 1 : room;
                    content.append(line, 0, end);
                }
                break;
            }
            if (separator != 0) {
                content.append('\n');
            }
            content.append(line);
        }
        int endLine = next == from ? start - (content.isEmpty() ? 1 : 0) : next;
        return new Result(json.objectNode().put("path", file.relative()).put("content", content.toString())
            .put("startLine", start).put("endLine", endLine).put("totalLines", lines.size()), next < lines.size());
    }

    Result write(Workspace space, String path, String text, boolean overwrite) throws IOException {
        byte[] bytes = encode(text);
        Checked file = space.resolve(path, true);
        if (file.exists() && !overwrite) {
            throw failure(ErrorCode.CONFLICT, "File already exists");
        }
        replace(file, bytes);
        return new Result(json.objectNode().put("path", file.relative()).put("bytesWritten", bytes.length), false);
    }

    Result edit(Workspace space, String path, String oldText, String newText) throws IOException {
        if (oldText.isEmpty()) {
            throw failure(ErrorCode.INVALID_ARGUMENT, "oldText must not be empty");
        }
        Checked file = space.resolve(path, false);
        String text = readText(file);
        int match = text.indexOf(oldText);
        if (match < 0 || text.indexOf(oldText, match + 1) >= 0) {
            throw failure(ErrorCode.CONFLICT, "oldText must match exactly once");
        }
        if ((long) text.length() - oldText.length() + newText.length() > MAX_BYTES) {
            throw failure(ErrorCode.OUTPUT_LIMIT, "Edited file exceeds the size limit");
        }
        replace(file, encode(text.substring(0, match) + newText + text.substring(match + oldText.length())));
        return new Result(json.objectNode().put("path", file.relative()).put("replacements", 1), false);
    }

    Result list(Workspace space, String path, int depth, boolean tree, String query) throws IOException {
        Checked directory = space.resolve(path, false);
        if (!directory.directory()) {
            throw failure(ErrorCode.INVALID_ARGUMENT, "Path must be a directory");
        }
        ArrayNode items = json.arrayNode();
        Traversal traversal = new Traversal(space, items, depth, tree, query);
        traversal.visit(directory, 1);
        ObjectNode data = json.objectNode();
        data.set(query == null ? "entries" : "matches", items);
        return new Result(data, traversal.truncated);
    }

    <T> T operate(ExecutionContext context, Operation<T> operation) throws IOException {
        // B01 uses the same monitor. A running sandbox command cannot swap paths during a file operation.
        synchronized (paths) {
            ensureActive(context);
            return operation.run(new Workspace(paths.workspace(context), context));
        }
    }

    private static String readText(Checked file) throws IOException {
        return decodeText(readBytes(file, MAX_BYTES), MAX_BYTES);
    }

    static String decodeText(byte[] bytes, int limit) throws CharacterCodingException {
        if (bytes.length > limit) {
            throw failure(ErrorCode.OUTPUT_LIMIT, "File exceeds the size limit");
        }
        return ensureText(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
    }

    private static byte[] readBytes(Checked file, int limit) throws IOException {
        return readFile(file, input -> input.readNBytes(limit + 1));
    }

    private static <T> T readFile(Checked file, FileReader<T> reader) throws IOException {
        if (!file.exists() || file.directory()) {
            throw failure(ErrorCode.INVALID_ARGUMENT, "Path must be a regular file");
        }
        file.verify();
        T value;
        try (InputStream input = Files.newInputStream(file.path(), NOFOLLOW)) {
            value = reader.read(input);
        }
        file.verify();
        return value;
    }

    private static String ensureText(String text) {
        if (text.indexOf('\0') >= 0) {
            throw failure(ErrorCode.INVALID_ARGUMENT, "File content must be UTF-8 text");
        }
        return text;
    }

    private static byte[] encode(String text) throws CharacterCodingException {
        if (text.length() > MAX_BYTES) {
            throw failure(ErrorCode.OUTPUT_LIMIT, "File exceeds the size limit");
        }
        ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(ensureText(text)));
        if (encoded.remaining() > MAX_BYTES) {
            throw failure(ErrorCode.OUTPUT_LIMIT, "File exceeds the size limit");
        }
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        return bytes;
    }

    private static void replace(Checked file, byte[] bytes) throws IOException {
        if (file.directory()) {
            throw failure(ErrorCode.INVALID_ARGUMENT, "Path must be a regular file");
        }
        file.verify();
        Path staged = Files.createTempFile(file.path().getParent(), ".assistant-write-", ".tmp");
        try {
            Files.write(staged, bytes, NOFOLLOW);
            if (file.exists() && Files.getFileStore(file.path()).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(staged, Files.getPosixFilePermissions(file.path(), NOFOLLOW));
            }
            file.verify();
            if (file.exists()) {
                Files.move(staged, file.path(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.createLink(file.path(), staged);
            }
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    static ErrorInfo ioError(IOException ex) {
        return switch (ex) {
            case CharacterCodingException ignored -> new ErrorInfo(ErrorCode.INVALID_ARGUMENT, "File content must be UTF-8 text", false);
            case NoSuchFileException ignored -> new ErrorInfo(ErrorCode.NOT_FOUND, "Workspace path does not exist", false);
            case FileAlreadyExistsException ignored -> new ErrorInfo(ErrorCode.CONFLICT, "Workspace path already exists", false);
            case AccessDeniedException ignored -> new ErrorInfo(ErrorCode.ACCESS_DENIED, "Unable to access workspace path", false);
            default -> new ErrorInfo(ErrorCode.TOOL_FAILED, "Workspace operation failed", false);
        };
    }

    private static void ensureActive(ExecutionContext context) {
        if (Thread.currentThread().isInterrupted()) {
            throw failure(ErrorCode.INTERRUPTED, "Workspace operation interrupted");
        }
        if (!Instant.now().isBefore(context.getDeadline())) {
            throw failure(ErrorCode.DEADLINE_EXCEEDED, "Task deadline exceeded");
        }
    }

    static ContractException failure(ErrorCode code, String message) {
        return new ContractException(new ErrorInfo(code, message, false));
    }

    record Result(ObjectNode data, boolean truncated) {}

    interface Operation<T> {
        T run(Workspace workspace) throws IOException;
    }

    interface FileReader<T> {
        T read(InputStream input) throws IOException;
    }

    record Workspace(Path root, ExecutionContext context) {
        Checked resolve(String relative, boolean allowMissing) throws IOException {
            return new Checked(this, WorkspacePaths.relativeSegments(relative), allowMissing);
        }

        void requireDirectory(String relative) throws IOException {
            if (!resolve(relative, false).directory()) {
                throw failure(ErrorCode.INVALID_ARGUMENT, "Path must be a directory");
            }
        }

        byte[] prefixIfPresent(String relative, int limit) throws IOException {
            return readIfPresent(relative, input -> input.readNBytes(limit + 1));
        }

        <T> T readIfPresent(String relative, FileReader<T> reader) throws IOException {
            Checked file;
            try {
                file = resolve(relative, false);
            } catch (NoSuchFileException ex) {
                return null;
            }
            return readFile(file, reader);
        }

        List<String> directoriesIfPresent(String relative, int limit) throws IOException {
            Checked directory;
            try {
                directory = resolve(relative, false);
            } catch (NoSuchFileException ex) {
                return List.of();
            }
            if (!directory.directory()) {
                throw failure(ErrorCode.INVALID_ARGUMENT, "Skill catalogue path must be a directory");
            }
            directory.verify();
            List<String> names = new ArrayList<>();
            int seen = 0;
            try (var entries = Files.newDirectoryStream(directory.path())) {
                for (Path entry : entries) {
                    if (++seen > limit) {
                        throw failure(ErrorCode.OUTPUT_LIMIT, "Skill catalogue exceeds the entry limit");
                    }
                    var attributes = Files.readAttributes(entry, BasicFileAttributes.class, NOFOLLOW);
                    if (attributes.isDirectory() && !attributes.isSymbolicLink() && !attributes.isOther()) {
                        names.add(entry.getFileName().toString());
                    }
                }
            } catch (DirectoryIteratorException ex) {
                throw ex.getCause();
            }
            directory.verify();
            names.sort(Comparator.naturalOrder());
            return names;
        }
    }

    private static final class Checked {
        private final Workspace workspace;
        private final List<String> segments;
        private final List<BasicFileAttributes> chain;
        private final Path path;

        Checked(Workspace workspace, List<String> segments, boolean allowMissing) throws IOException {
            this.workspace = workspace;
            this.segments = List.copyOf(segments);
            this.path = workspace.root.resolve(String.join("/", segments));
            this.chain = inspect(allowMissing);
        }

        Path path() { return path; }
        String relative() { return segments.isEmpty() ? "." : String.join("/", segments); }
        boolean exists() { return chain.getLast() != null; }
        boolean directory() { return exists() && chain.getLast().isDirectory(); }

        void verify() throws IOException {
            ensureActive(workspace.context);
            List<BasicFileAttributes> current = inspect(!exists());
            for (int index = 0; index < chain.size(); index++) {
                if (!sameEntry(chain.get(index), current.get(index), index == chain.size() - 1)) {
                    throw failure(ErrorCode.CONFLICT, "Workspace path changed during the operation");
                }
            }
        }

        private List<BasicFileAttributes> inspect(boolean allowMissing) throws IOException {
            List<BasicFileAttributes> result = new ArrayList<>();
            Path current = workspace.root;
            for (int index = 0; index <= segments.size(); index++) {
                boolean leaf = index == segments.size();
                try {
                    BasicFileAttributes entry = Files.readAttributes(current, BasicFileAttributes.class, NOFOLLOW);
                    if (entry.isSymbolicLink() || entry.isOther() || !current.toRealPath().equals(current)) {
                        throw failure(ErrorCode.ACCESS_DENIED, "Workspace path redirects to another location");
                    }
                    if (!entry.isDirectory() && (!leaf || !entry.isRegularFile())) {
                        throw failure(ErrorCode.INVALID_ARGUMENT, "Workspace path is not a regular file or directory");
                    }
                    result.add(entry);
                } catch (NoSuchFileException ex) {
                    if (!leaf || !allowMissing) {
                        throw ex;
                    }
                    result.add(null);
                }
                if (!leaf) {
                    current = current.resolve(segments.get(index));
                }
            }
            return result;
        }

        private static boolean sameEntry(BasicFileAttributes before, BasicFileAttributes after, boolean leaf) {
            if (before == null || after == null) {
                return before == after;
            }
            return Objects.equals(before.fileKey(), after.fileKey())
                && before.creationTime().equals(after.creationTime())
                && before.isDirectory() == after.isDirectory()
                && (!leaf || before.isDirectory()
                    || before.size() == after.size() && before.lastModifiedTime().equals(after.lastModifiedTime()));
        }
    }

    private final class Traversal {
        private final Workspace workspace;
        private final ArrayNode items;
        private final int maxDepth;
        private final boolean tree;
        private final String query;
        private int remaining = MAX_ENTRIES;
        private boolean truncated;

        Traversal(Workspace workspace, ArrayNode items, int maxDepth, boolean tree, String query) {
            this.workspace = workspace;
            this.items = items;
            this.maxDepth = maxDepth;
            this.tree = tree;
            this.query = query == null ? null : query.toLowerCase(Locale.ROOT);
        }

        void visit(Checked directory, int depth) throws IOException {
            directory.verify();
            List<String> names = new ArrayList<>();
            try (var children = Files.newDirectoryStream(directory.path())) {
                for (Path child : children) {
                    if (names.size() == remaining || depth > maxDepth) {
                        truncated = true;
                        break;
                    }
                    names.add(child.getFileName().toString());
                }
            } catch (DirectoryIteratorException ex) {
                throw ex.getCause();
            }
            directory.verify();
            names.sort(Comparator.naturalOrder());
            for (String name : names) {
                if (remaining == 0) {
                    truncated = true;
                    break;
                }
                remaining--;
                List<String> segments = new ArrayList<>(directory.segments);
                segments.add(name);
                Checked child;
                try {
                    child = new Checked(workspace, segments, false);
                } catch (ContractException ex) {
                    if (ex.getError().getCode() != ErrorCode.ACCESS_DENIED
                            && ex.getError().getCode() != ErrorCode.INVALID_ARGUMENT) {
                        throw ex;
                    }
                    continue;
                }
                if (query != null) {
                    if (!child.directory() && name.toLowerCase(Locale.ROOT).contains(query)) {
                        items.addObject().put("path", child.relative());
                    }
                } else {
                    ObjectNode entry = items.addObject().put("path", child.relative())
                        .put("type", child.directory() ? "directory" : "file");
                    if (tree) {
                        entry.put("depth", depth);
                    } else {
                        entry.put("name", name);
                    }
                }
                if (child.directory() && (tree || query != null)) {
                    visit(child, depth + 1);
                }
            }
        }
    }
}
