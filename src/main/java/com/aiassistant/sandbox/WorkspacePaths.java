package com.aiassistant.sandbox;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.common.ExecutionContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

@Component
public final class WorkspacePaths {
    private final Path root;

    public WorkspacePaths(@Value("${assistant.sandbox.workspace-root}") Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    public Path workspace(ExecutionContext context) {
        Path realRoot = directory(root, ErrorCode.SANDBOX_UNAVAILABLE);
        Path owner = childDirectory(realRoot, context.getOwnerId().toString(), ErrorCode.ACCESS_DENIED);
        return childDirectory(owner, context.getWorkspaceId().toString(), ErrorCode.ACCESS_DENIED);
    }

    WorkingDirectory workingDirectory(ExecutionContext context, String requestedCwd) {
        List<String> segments = relativeSegments(requestedCwd);
        Path workspace = workspace(context);
        Path current = workspace;
        for (String segment : segments) {
            current = childDirectory(current, segment, ErrorCode.NOT_FOUND);
        }
        return new WorkingDirectory(workspace, String.join("/", segments));
    }

    public static List<String> relativeSegments(String path) {
        String portable = path.replace('\\', '/');
        if (portable.isBlank() || portable.startsWith("/") || portable.indexOf(':') >= 0) {
            throw failure(ErrorCode.ACCESS_DENIED, "Path must be relative to the workspace");
        }
        List<String> segments = new ArrayList<>();
        for (String segment : portable.split("/")) {
            if (segment.isEmpty() || segment.equals(".")) {
                continue;
            }
            if (segment.equals("..")) {
                throw failure(ErrorCode.ACCESS_DENIED, "Path cannot use parent components");
            }
            try {
                Path name = Path.of(segment);
                if (name.isAbsolute() || name.getNameCount() != 1) {
                    throw failure(ErrorCode.ACCESS_DENIED, "Invalid path component");
                }
            } catch (InvalidPathException ex) {
                throw failure(ErrorCode.INVALID_ARGUMENT, "Invalid path component");
            }
            segments.add(segment);
        }
        return segments;
    }

    private static Path childDirectory(Path parent, String name, ErrorCode missingCode) {
        Path child = parent.resolve(name);
        Path real = directory(child, missingCode);
        if (!real.equals(child)) {
            throw failure(ErrorCode.ACCESS_DENIED, "Workspace directory redirects to another path");
        }
        return real;
    }

    private static Path directory(Path path, ErrorCode missingCode) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || attributes.isOther()) {
                throw failure(ErrorCode.ACCESS_DENIED, "Workspace cannot use linked directories");
            }
            if (!attributes.isDirectory()) {
                throw failure(missingCode, "Workspace directory is unavailable");
            }
            return path.toRealPath();
        } catch (NoSuchFileException ex) {
            throw failure(missingCode, "Workspace directory is unavailable");
        } catch (IOException | SecurityException ex) {
            throw failure(ErrorCode.ACCESS_DENIED, "Unable to access workspace directory");
        }
    }

    private static ContractException failure(ErrorCode code, String message) {
        return new ContractException(new ErrorInfo(code, message, false));
    }

    record WorkingDirectory(Path workspace, String relativePath) {}
}
