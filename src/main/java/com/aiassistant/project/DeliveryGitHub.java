package com.aiassistant.project;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import java.util.zip.ZipInputStream;

import static com.aiassistant.project.QualityGate.*;

/** Narrow write interface. Neither the model nor GitHub response fields choose the API endpoint. */
@Component
class DeliveryGitHub {
    private static final int LIMIT=8*1024*1024;
    private final String token;
    private final ObjectMapper json;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    DeliveryGitHub(ObjectMapper json,@Value("${assistant.project.delivery-token:}") String token) {
        this.json=json;
        this.token=token.strip();
    }

    boolean configured() { return !token.isBlank(); }

    void publish(DevelopmentGit git, DevelopmentGit.Target target, String repo) {
        git.publish(target,repo,token);
    }

    JsonNode get(String repo,String path) {
        return request(repo,path,"GET",null);
    }

    static final class IssueDenied extends RuntimeException {}

    JsonNode createIssue(String repo, BacklogIdea draft) {
        return request(repo,"/issues","POST",json.createObjectNode()
                .put("title",draft.title()).put("body",draft.body()));
    }

    void addBlocker(String repo, int number, long blockerId) {
        request(repo,"/issues/"+number+"/dependencies/blocked_by","POST",
                json.createObjectNode().put("issue_id",blockerId));
    }

    JsonNode create(String repo,DevelopmentGit.Target target,int criteria) {
        String body=marker(target)+"\n\nCloses #"+target.number()+"\n\n"
                +"Проверена локальная версия `"+target.parent()+"` от `"+target.base()+"`.\n\n"
                +"Актуальные проверки в изолированной среде пройдены. Независимое ревью Astra подтвердило "
                +criteria+" из "+criteria+" критериев задачи.\n\n"
                +"### Как проверить\n\n"
                +"- `dotnet build game/Client/Client.csproj`\n"
                +"- `dotnet test tests/Rules/Rules.Tests.csproj`\n"
                +"- Для запуска сцены и экспорта Windows следуйте README.\n\n"
                +"Итоговые проверки и отчёты покрытия публикуются в GitHub Actions. "
                +"При отсутствии базы сравнения решение принимает владелец.";
        return request(repo,"/pulls","POST",json.createObjectNode().put("head",target.branch()).put("base","main")
                .put("title",String.format(Locale.ROOT,"[G%02d] Реализация задачи #%d",target.number(),target.number()))
                .put("body",body).put("maintainer_can_modify",false));
    }

    static String marker(DevelopmentGit.Target target) {
        return "<!-- assistant-pr-v1 "+target.branch()+" "+target.parent()+" -->";
    }

    void merge(Pull pull) {
        var result=request(pull.repo(),"/pulls/"+pull.number()+"/merge","PUT",
                json.createObjectNode().put("sha",pull.head()).put("merge_method","merge"));
        require(result.path("merged").isBoolean() && result.path("merged").booleanValue(),"GitHub не подтвердил слияние.");
    }

    private HttpRequest.Builder api(String repo,String path) {
        if (!configured() || !GitHubIssues.validRepository(repo) || !path.matches("(/[^#]*)?"))
            throw new Hold("Проверьте конфигурацию публикации.");
        return HttpRequest.newBuilder(URI.create("https://api.github.com/repos/"+repo+path))
                .header("Accept","application/vnd.github+json").header("X-GitHub-Api-Version","2022-11-28")
                .header("User-Agent","ai-assistant-delivery").header("Authorization","Bearer "+token);
    }

    private JsonNode request(String repo,String path,String method,JsonNode data) {
        var builder=api(repo,path);
        if(data!=null) builder.header("Content-Type","application/json")
                .method(method,HttpRequest.BodyPublishers.ofString(data.toString()));
        var response=send(builder);
        if (path.equals("/issues") && method.equals("POST")
                && Set.of(401,403,404,410,422).contains(response.status)) throw new IssueDenied();
        if(response.status==401 || response.status==403) throw new Hold("GitHub отказал в доступе. Проверьте PROJECT_DELIVERY_TOKEN и лимиты.");
        if(response.status==409 || response.status==405) throw new Hold("GitHub заблокировал операцию. Проверьте SHA и правила ветки.");
        if(response.status==422 && !method.equals("POST")) throw new Hold("GitHub отклонил слияние.");
        if(response.status!=200 && response.status!=201) throw new Unavailable();
        return parse(response.body);
    }

    private JsonNode parse(byte[] bytes) {
        try {
            var result=json.readerFor(JsonNode.class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(bytes);
            if(result==null) throw new Hold("Нет данных GitHub.");
            return result;
        } catch (IOException invalid) {
            throw new Hold("Некорректный JSON ответа GitHub или отчёта.");
        }
    }

    static final class Unavailable extends RuntimeException {}
    private record Response(int status,HttpHeaders headers,byte[] body) {}
    private Response send(HttpRequest.Builder builder) {
        try {
            var response=http.send(builder.timeout(Duration.ofSeconds(16)).build(),HttpResponse.BodyHandlers.ofInputStream());
            try(var in=response.body()) {
                var bytes=in.readNBytes(LIMIT+1);
                require(bytes.length<=LIMIT,"Ответ GitHub превышает лимит.");
                return new Response(response.statusCode(),response.headers(),bytes);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new Unavailable();
        } catch (IOException e) {
            throw new Unavailable();
        }
    }

    Map<String,JsonNode> reports(String repo,JsonNode artifact,Set<String> paths) {
        var response=send(api(repo,"/actions/artifacts/"+artifact.path("id").asLong()+"/zip"));
        if (response.status==302) {
            URI uri=URI.create(response.headers.firstValue("Location").orElse(""));
            require(allowedDownload(uri),"Не подтверждён сервер отчётов GitHub.");
            // Never forward the GitHub token to the signed blob URL.
            response=send(HttpRequest.newBuilder(uri));
        }
        if (response.status!=200) throw new Unavailable();
        return unpack(response.body,artifact.path("digest").asText(),paths);
    }

    static boolean allowedDownload(URI uri) {
        String host=uri.getHost();
        return "https".equals(uri.getScheme()) && uri.getRawUserInfo()==null && (uri.getPort()==-1 || uri.getPort()==443)
                && host!=null && (host.endsWith(".blob.core.windows.net") || host.endsWith(".actions.githubusercontent.com")
                || host.equals("objects.githubusercontent.com"));
    }

    Map<String,JsonNode> unpack(byte[] bytes,String digest,Set<String> paths) {
        try {
            var sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            require(digest.equals("sha256:"+sha),"Не совпала контрольная сумма артефакта.");
            var result=new HashMap<String,JsonNode>();
            int remaining=LIMIT;
            try(var zip=new ZipInputStream(new ByteArrayInputStream(bytes))) {
                for(var entry=zip.getNextEntry();entry!=null;entry=zip.getNextEntry()) {
                    String name=entry.getName();
                    require(paths.contains(name) && !entry.isDirectory() && !result.containsKey(name),
                            "Неожиданный файл в артефакте.");
                    byte[] data=zip.readNBytes(remaining+1);
                    remaining-=data.length;
                    require(remaining>=0,"Превышен размер отчётов.");
                    result.put(name,parse(data));
                }
            }
            return result;
        } catch (IOException|NoSuchAlgorithmException|IllegalArgumentException ex) {
            throw new Hold("Архив отчёта повреждён.");
        }
    }
}
