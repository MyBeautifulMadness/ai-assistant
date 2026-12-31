package com.aiassistant.project;

import com.aiassistant.contracts.common.ContractException;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class DevelopmentGitTest {
    @Test
    void refusesMovedBaseAndOutOfOrderCommits(@TempDir Path temp) throws Exception {
        Path source = temp.resolve("source");
        try (var git = Git.init().setInitialBranch("main").setDirectory(source.toFile()).call()) {
            Files.writeString(source.resolve("README.md"), "Base\n");
            Files.writeString(source.resolve(".env"), "ignored");
            git.add().addFilepattern(".").call();
            String sha = git.commit().setAuthor("Test","test@localhost").setCommitter("Test","test@localhost")
                    .setMessage("Fixture").call().name();
            var agent = new DevelopmentGit(temp.resolve("work").toString()) {
                @Override String origin(String repo) { return source.toUri().toString(); }
            };
            var stale = new DevelopmentGit.Target(UUID.randomUUID(),1,1,1,"b".repeat(40),"b".repeat(40));
            assertThatThrownBy(() -> agent.load(stale,"team/game")).isInstanceOf(ContractException.class);
            var target = new DevelopmentGit.Target(UUID.randomUUID(),1,1,1,sha,sha);
            assertThat(agent.load(target,"team/game")).containsOnlyKeys("README.md");
            var patch = new DevelopmentPatch("Изменения",Map.of("game/Rules/Unit.cs","class Unit {}\n"));
            String first = agent.prepare(target,1,patch);
            String second = agent.prepare(target,1,new DevelopmentPatch("Другая версия",Map.of("README.md","Other\n")));
            agent.advance(target,first);
            assertThatThrownBy(() -> agent.advance(target,second)).isInstanceOf(ContractException.class);
            assertThatThrownBy(() -> agent.load(target,"team/game")).isInstanceOf(ContractException.class);
            var current = new DevelopmentGit.Target(target.review(),1,1,1,sha,first);
            assertThat(agent.diff(current).after()).containsOnlyKeys("game/Rules/Unit.cs");
            agent.publish(current,"team/game","test-only");
            agent.publish(current,"team/game","test-only");
            assertThat(git.getRepository().resolve(current.ref()).name()).isEqualTo(first);
            String next = agent.prepare(current,2,new DevelopmentPatch("Правка",Map.of("README.md","Other\n")));
            agent.advance(current,next);
            var revised = new DevelopmentGit.Target(target.review(),1,1,1,sha,next);
            assertThatThrownBy(() -> agent.publish(revised,"team/game","test-only")).isInstanceOf(QualityGate.Hold.class);
            assertThat(git.getRepository().resolve(target.ref()).name()).isEqualTo(first);
            assertThatThrownBy(() -> agent.diff(current)).isInstanceOf(ContractException.class);
            assertThatThrownBy(() -> agent.requireTip(current)).isInstanceOf(ContractException.class);
            var diff = agent.diff(new DevelopmentGit.Target(target.review(),1,1,1,sha,next));
            assertThat(diff.before()).containsExactlyEntriesOf(Map.of("README.md","Base\n"));
            assertThat(diff.after()).containsOnlyKeys("game/Rules/Unit.cs","README.md").containsEntry("README.md","Other\n");
            assertThat(git.status().call().isClean()).isTrue();
            assertThat(git.getRepository().resolve("HEAD").name()).isEqualTo(sha);
        }
    }
}
