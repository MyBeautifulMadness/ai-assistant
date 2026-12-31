package com.aiassistant.project;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Only data on the orphan gh-pages branch. Never check out or execute remote content. */
@Component
class DevlogPages {
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(6)).build();
    private static final String REF="refs/heads/gh-pages";
    private static final String MARK="<!-- assistant-devlog:v1 -->";
    private static final Pattern LINK=Pattern.compile("https://github\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/(issues|pull)/(\\d+)");
    static String url(String repo,LocalDate day) {
        String[] parts=repo.split("/");
        return "https://"+parts[0].toLowerCase(java.util.Locale.ROOT)+".github.io/"+parts[1]+"/#"+day;
    }

    boolean live(String repo,LocalDate day,String body) throws InterruptedException {
        if(!DevlogReport.safe(repo,body)) return false;
        var uri=URI.create(url(repo,day).split("#",2)[0]+"?devlog="+day);
        var request=HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofSeconds(15)).GET().build();
        try {
            var response=http.send(request,HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return response.statusCode()==200 && response.body().contains(article(day,body).strip());
        } catch(IOException e) {
            return false;
        }
    }

    static String article(LocalDate day,String body) {
        StringBuilder card=new StringBuilder("<article id=\""+day+"\"><header><span>DEVLOG</span><a href=\"#"
                +day+"\">"+DevlogReport.label(day)+"</a></header>");
        for(String block:body.substring(body.indexOf('\n')+1).strip().split("\n\n")) {
            if(block.equals(body.lines().skip(1).findFirst().orElse(""))) continue;
            card.append(block.startsWith("Расход")?"<div class=\"cost\">":"<div>");
            for(String line:block.lines().toList()) {
                var m=LINK.matcher(line);
                if(m.matches()) card.append("<a class=\"link\" href=\"").append(line).append("\">")
                        .append("issues".equals(m.group(1))?"Issue":"PR").append(" #").append(m.group(2)).append(" ↗</a>");
                else card.append(line.startsWith("Задача №")?"<h3>":"<p>").append(line.replace("&","&amp;")
                        .replace("<","&lt;").replace(">","&gt;")).append(line.startsWith("Задача №")?"</h3>":"</p>");
            }
            card.append("</div>");
        }
        return card.append("</article>\n").toString();
    }

    String publish(String repo,LocalDate day,String body) throws IOException,InterruptedException {
        if(!DevlogReport.safe(repo,body)) throw new IllegalArgumentException();
        return push("https://github.com/"+repo+".git",repo,day,body);
    }

    String push(String remote,String repo,LocalDate day,String body) throws IOException,InterruptedException {
        Path tmp=Files.createTempDirectory("devlog-pages-");
        try {
            git(tmp,"init","-q","--initial-branch=gh-pages");
            String marker="devlog-v1 "+repo;
            String prior=git(tmp,"ls-remote","--heads",remote,REF).strip();
            String page;
            if(prior.isEmpty()) {
                try(var stream=DevlogPages.class.getResourceAsStream("/devlog/index.html")) {
                    if(stream==null) throw new IOException();
                    page=new String(stream.readAllBytes(),StandardCharsets.UTF_8).replace("{{repo}}",repo)
                            .replace("{{game}}",repo.split("/")[1]);
                }
            } else {
                git(tmp,"fetch","--no-tags","--depth=1",remote,REF);
                if(!git(tmp,"show","FETCH_HEAD:.assistant-devlog").strip().equals(marker)) throw new IllegalArgumentException();
                String head=git(tmp,"rev-parse","FETCH_HEAD").strip();
                page=git(tmp,"show","FETCH_HEAD:index.html");
                if(!page.contains(MARK)) throw new IllegalArgumentException();
                if(page.contains("<article id=\""+day+"\">")) {
                    if(!git(tmp,"show","FETCH_HEAD:devlog/"+day+".md").strip().equals(body.strip())) throw new IllegalArgumentException();
                    return head;
                }
                git(tmp,"update-ref",REF,head);
                git(tmp,"read-tree",head);
            }
            String document=page.replace(MARK,MARK+"\n"+article(day,body));
            Files.writeString(tmp.resolve("index.html"),document);
            Files.writeString(tmp.resolve(".nojekyll"),"");
            Files.writeString(tmp.resolve(".assistant-devlog"),marker+"\n");
            Files.createDirectory(tmp.resolve("devlog"));
            Files.writeString(tmp.resolve("devlog/"+day+".md"),body+"\n");
            git(tmp,"add","-f","--","index.html",".assistant-devlog",".nojekyll","devlog/"+day+".md");
            git(tmp,"-c","user.name=Game Devlog","-c","user.email=devlog@users.noreply.github.com",
                    "commit","--no-gpg-sign","-q","-m","Devlog "+day);
            String sha=git(tmp,"rev-parse","HEAD").strip();
            git(tmp,"push","--porcelain",remote,"HEAD:"+REF);
            return sha;
        } finally {
            try(var paths=Files.walk(tmp)) {
                for(Path p:paths.sorted(Comparator.reverseOrder()).toList()) {
                    if(!Files.isWritable(p)) p.toFile().setWritable(true);
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    private static String git(Path tmp,String... args) throws IOException,InterruptedException {
        var command=new java.util.ArrayList<>(java.util.List.of("git","-c","credential.interactive=false",
                "-c","core.autocrlf=false","-c","core.hooksPath="+tmp.resolve("empty-hooks")));
        command.addAll(java.util.List.of(args));
        var out=tmp.resolve("git-result");
        var builder=new ProcessBuilder(command).directory(tmp.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(out.toFile());
        builder.environment().keySet().removeIf(k->k.startsWith("GIT_") || k.contains("TOKEN") || k.contains("SECRET"));
        builder.environment().put("GIT_TERMINAL_PROMPT","0");
        builder.environment().put("GCM_INTERACTIVE","never");
        Process process=builder.start();
        try {
            if(!process.waitFor(40,TimeUnit.SECONDS) || process.exitValue()!=0 || Files.size(out)>8_000_000)
                throw new IOException("Devlog Git operation unavailable");
            return Files.readString(out);
        } finally {
            if(process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
}
