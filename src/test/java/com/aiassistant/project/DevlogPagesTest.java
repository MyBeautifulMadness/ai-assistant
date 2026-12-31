package com.aiassistant.project;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.LocalDate;
import static org.assertj.core.api.Assertions.*;

class DevlogPagesTest {
    @Test void appendsToTheSameArchiveAndNeverPublishesTwice(@TempDir Path repo) throws Exception {
        try(var git=org.eclipse.jgit.api.Git.init().setBare(true).setDirectory(repo.toFile()).call()) {
            var pages=new DevlogPages();
            String text="Дневник\nproject\n\nЗадача №1\nhttps://github.com/team/project/issues/1\n\nРасход проекта";
            var day=LocalDate.of(2026,1,1);
            assertThat(DevlogReport.safe("team/project",text)).isTrue();
            String one=pages.push(repo.toString(),"team/project",day,text);
            assertThat(pages.push(repo.toString(),"team/project",day,text)).isEqualTo(one);
            var two=pages.push(repo.toString(),"team/project",day.plusDays(1),text);
            assertThat(two).isNotEqualTo(one);
            var r=git.getRepository();
            assertThat(r.resolve("refs/heads/main")).isNull();
            String html=new String(r.open(r.resolve("refs/heads/gh-pages:index.html")).getBytes(),java.nio.charset.StandardCharsets.UTF_8);
            assertThat(html).containsOnlyOnce("01.01.2026").contains("02.01.2026","Issue #1").doesNotContain("{{repo}}");
            assertThat(r.resolve("refs/heads/gh-pages:devlog/2026-01-01.md")).isNotNull();
        }
    }

    @Test void filterRejectsPrivateFieldsAndArbitraryLinks() {
        for(String s:new String[]{"a@b.c","tg://private","https://example.org","C:\\Users\\me","<script>",
                "github_pat_test","123456789:abcdefghijklmnopqrstuvwxyz","/home/name/.env"})
            assertThat(DevlogReport.safe("team/project",s)).as(s).isFalse();
    }
}
