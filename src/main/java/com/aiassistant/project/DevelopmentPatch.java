package com.aiassistant.project;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Data-only contract. A path is validated before it reaches Git or a temporary source tree. */
record DevelopmentPatch(String summary, Map<String, String> changes) {
    private static final Pattern FILE = Pattern.compile(
            "(?:game|tests|tools|scripts)/[A-Za-z0-9_./-]+\\.(?:cs|csproj|props|targets|json|godot|tscn|tres|gd|uid|cfg|gdshader|svg|md|ps1|sh|py|runsettings)"
            + "|(?:README\\.md|global\\.json|[A-Za-z0-9_-]+\\.slnx?|Directory\\.(?:Build\\.(?:props|targets)|Packages\\.props))"
            + "|\\.github/workflows/[A-Za-z0-9_-]+\\.ya?ml");
    private static final Pattern SECRETS = Pattern.compile(
            "(?i)-----BEGIN [A-Z ]*PRIVATE KEY-----|gh[pousr]_[A-Za-z0-9]{28,}|github_pat_[A-Za-z0-9_]{20,}"
            + "|sk-[A-Za-z0-9_-]{20,}|\\d{8,12}:[A-Za-z0-9_-]{35}|(?:[A-Z]:[\\\\/](?:Users|projects)[\\\\/]|/home/[^/]+/)");
    static boolean writable(String path) {
        if (path.length() > 166 || !FILE.matcher(path).matches()) return false;
        for (String part : path.split("/")) {
            if (part.equals(".github")) continue;
            if (part.isEmpty() || part.startsWith(".") || part.endsWith(".") || part.equalsIgnoreCase("AGENTS.md")
                    || part.equalsIgnoreCase("SKILL.md") || part.matches("(?i)(?:aux|prn|nul|con|com[0-9]|lpt[0-9])(?:\\..*)?")
                    || part.matches("(?i)bin|obj|node_modules|packages|build-artifacts")) return false;
        }
        return !path.substring(1).contains("/.github");
    }

    static boolean safe(String text) {
        return !text.isBlank() && text.indexOf(0) < 0 && !SECRETS.matcher(text).find()
                && StandardCharsets.UTF_8.newEncoder().canEncode(text);
    }

    // Only controlled labels, indices and counts may enter the error ledger or correction prompt.
    static ContractException reject(String reason) {
        return new ContractException(new ErrorInfo(ErrorCode.PATCH_REJECTED,reason,false));
    }

    static ContractException unsafe(String reason) {
        return new ContractException(new ErrorInfo(ErrorCode.PATCH_UNSAFE,reason,false));
    }

    static JsonNode decode(ObjectMapper json, String content) {
        if (content==null) throw reject("JSON · ответ отсутствует.");
        JsonNode value;
        try {
            value = json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(content);
        } catch (IOException ex) {
            if (SECRETS.matcher(content).find()) throw unsafe("SENSITIVE · возможны чувствительные данные.");
            throw reject("JSON · верни один объект без обёртки Markdown, повторных ключей и лишнего текста.");
        }
        if (value == null || !value.isObject()) throw reject("JSON · ожидается объект с полями summary, files и blocked.");
        return value;
    }

    static DevelopmentPatch parse(ObjectMapper json, String content, Map<String, String> current, List<String> visible) {
        return validate(decode(json,content),current,visible);
    }

    static String blocked(JsonNode value) {
        if (!value.hasNonNull("blocked")) return null;
        if (!value.path("blocked").isTextual() || value.size()!=3 || !value.path("summary").isTextual()
                || !value.path("summary").asText().isEmpty() || !value.path("files").isArray() || !value.path("files").isEmpty())
            throw unsafe("BLOCKED · остановка несовместима с одновременной правкой файлов.");
        String reason = value.path("blocked").asText().strip();
        if (!safe(reason) || reason.length()>320 || reason.matches("(?s).*\\p{C}.*"))
            throw unsafe("BLOCKED · недопустимое описание причины остановки.");
        return reason;
    }

    static DevelopmentPatch validate(JsonNode value, Map<String, String> current, List<String> visible) {
        // A recoverable mistake in the first file must not mask a hard stop further in the response.
        if (value.hasNonNull("blocked")) throw unsafe("BLOCKED · остановка не является правкой.");
        if (SECRETS.matcher(value.path("summary").asText()).find())
            throw unsafe("SUMMARY · обнаружены недопустимые данные в описании.");
        int index=0;
        for (var entry : value.path("files")) {
            String which = " · файл №" + (++index);
            String text=entry.path("content").asText("");
            if (!text.isBlank() && !safe(text))
                throw unsafe("SENSITIVE" + which + " · возможны ключ, локальный путь или недопустимая кодировка.");
            if (!entry.path("path").isTextual()) continue;
            String path=entry.path("path").asText();
            if (!safe(path)) throw unsafe("PATH" + which + " · недопустимые данные в пути.");
            if (!writable(path) && !unsupportedExtension(path))
                throw unsafe("PATH" + which + " · путь вне разрешённых каталогов или защищённое имя файла.");
            if (current.containsKey(path) && !visible.contains(path))
                throw unsafe("HIDDEN" + which + " · попытка заменить файл, отсутствующий в контексте.");
        }
        if (!value.path("summary").isTextual() || !value.path("files").isArray()
                || value.size()!=3 || !value.path("blocked").isNull())
            throw reject("SCHEMA · нужны только summary, массив files и blocked=null.");
        String summary = value.path("summary").asText().strip();
        var files = value.path("files");
        if (summary.isEmpty() || summary.length() > 320 || summary.matches("(?s).*\\p{C}.*"))
            throw reject("SUMMARY · нужна одна строка от 1 до 320 символов, получено " + summary.length() + ".");
        if (!safe(summary)) throw unsafe("SUMMARY · обнаружены недопустимые данные в описании.");
        if (files.isEmpty() || files.size() > 12)
            throw reject("FILE_COUNT · получено " + files.size() + " файлов, допустимо от 1 до 12.");
        var changes = new TreeMap<String,String>(String.CASE_INSENSITIVE_ORDER);
        int size = 0;
        index = 0;
        for (var entry : files) {
            String which = " · файл №" + (++index);
            if (entry.size() != 2 || !entry.path("path").isTextual() || !entry.path("content").isTextual())
                throw reject("FILE_SCHEMA" + which + " · нужны только строки path и content.");
            String path = entry.path("path").asText();
            String text = entry.path("content").asText().replace("\r\n","\n");
            if (!writable(path)) throw reject("EXTENSION" + which + " · расширение " + path.substring(path.lastIndexOf('.'))
                    + " не разрешено, выбери поддерживаемый формат.");
            if (text.isBlank() || text.indexOf('\r')>=0)
                throw reject("CONTENT" + which + " · требуется полный непустой текст с переносами LF.");
            if (!text.endsWith("\n")) text += "\n";
            size += text.getBytes(StandardCharsets.UTF_8).length;
            if (size>40000) throw reject("BYTES" + which + " · уже " + size + " байт UTF-8, предел 40000. Уменьши объём правки.");
            if (text.equals(current.get(path))) throw reject("UNCHANGED" + which + " · исключи файл без изменений.");
            if (changes.put(path, text) != null) throw reject("DUPLICATE" + which + " · путь уже указан, объедини правки.");
            for (String existing : current.keySet()) {
                if (!existing.equals(path) && existing.equalsIgnoreCase(path))
                    throw reject("CASE" + which + " · используй точный регистр пути из paths.");
            }
        }
        return new DevelopmentPatch(summary, Map.copyOf(changes));
    }

    private static boolean unsupportedExtension(String path) {
        int dot=path.lastIndexOf('.');
        return dot>path.lastIndexOf('/')+1 && path.substring(dot).matches("\\.[a-zA-Z0-9]{1,10}")
                && writable(path.substring(0,dot)+".md");
    }

}
