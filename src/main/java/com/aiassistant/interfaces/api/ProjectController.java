package com.aiassistant.interfaces.api;

import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.common.PageRequest;
import com.aiassistant.project.ProjectService;
import com.aiassistant.project.ProjectCommands;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/project")
class ProjectController {
    private final ProjectService project;
    private final ProjectCommands commands;

    ProjectController(ProjectService project, ProjectCommands commands) {
        this.project = project;
        this.commands = commands;
    }

    record Command(String command) {}
    record Reply(String text) {}

    @PostMapping("/command")
    Reply command(@AuthenticationPrincipal UUID owner, @RequestBody Command request) {
        return new Reply(commands.cli(owner, request.command()));
    }

    @GetMapping
    ProjectService.Status status(@AuthenticationPrincipal UUID owner) {
        return project.status(owner);
    }

    @PostMapping("/sync")
    ProjectService.Status sync(@AuthenticationPrincipal UUID owner) {
        return project.sync(owner);
    }

    @GetMapping("/issues")
    Page<ProjectService.Entry> list(@AuthenticationPrincipal UUID owner,
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "20") int limit) {
        return project.issues(owner, new PageRequest(offset, limit));
    }

    @GetMapping("/issues/{number}")
    ProjectService.Entry issue(@AuthenticationPrincipal UUID owner, @PathVariable int number) {
        return project.issue(owner, number);
    }

    @GetMapping("/issues/{number}/analysis.md")
    ResponseEntity<String> analysis(@AuthenticationPrincipal UUID owner, @PathVariable int number) {
        return download(owner, number, false);
    }

    @GetMapping("/issues/{number}/artifacts")
    ResponseEntity<ProjectService.Artifacts> artifacts(@AuthenticationPrincipal UUID owner, @PathVariable int number) {
        var files = project.artifacts(owner, number);
        return files == null ? ResponseEntity.notFound().build()
                : ResponseEntity.ok().header("Cache-Control", "no-store").body(files);
    }

    @GetMapping("/issues/{number}/diagram.mmd")
    ResponseEntity<String> diagram(@AuthenticationPrincipal UUID owner, @PathVariable int number) {
        return download(owner, number, true);
    }

    private ResponseEntity<String> download(UUID owner, int number, boolean diagram) {
        String text = project.artifact(owner, number, diagram);
        if (text == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().contentType(new MediaType("text", "plain", java.nio.charset.StandardCharsets.UTF_8))
                .header("Cache-Control", "no-store")
                .header("Content-Disposition", "attachment; filename=issue-" + number + (diagram ? ".mmd" : ".md"))
                .body(text);
    }
}
