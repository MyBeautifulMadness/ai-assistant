package com.aiassistant.project;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Split independent deliverables locally. Never give the model authority to extend a plan. */
final class DevelopmentPlan {
    record Part(int step, int index, int count, String focus) {}
    record Scope(List<String> targets, List<String> inputs, int estimatedFiles, int estimatedBytes) {
        int priority(String path) {
            if (targets.stream().anyMatch(path::startsWith)) return -2;
            if (inputs.stream().anyMatch(path::startsWith)) return -1;
            return 0;
        }
    }

    private static final Pattern PATH = Pattern.compile(
            "(?:game|tests|tools|scripts|\\.github/workflows)/[A-Za-z0-9_./-]+|README\\.md|global\\.json|Directory\\.Packages\\.props");

    static boolean toolchain(String text) {
        String s=text.toLowerCase(Locale.ROOT);
        return s.contains("совместим") && s.contains("godot") && s.contains("sdk")
                && s.contains("провер") && !s.contains("закрепить") && !s.contains("зафиксировать");
    }

    // Estimates are prompt guidance. They never expand write access or change the reservation.
    static Scope scope(String text, Map<String,String> tree) {
        var targets=new LinkedHashSet<String>();
        var inputs=new LinkedHashSet<String>();
        String lower=text.toLowerCase(Locale.ROOT);
        var paths=PATH.matcher(text);
        while (paths.find()) {
            String name=paths.group().replaceFirst("[.]+$","");
            if (DevelopmentPatch.writable(name)) targets.add(name);
            else if (List.of("game/Rules","game/Client","tests/Rules","tests/Client").contains(name)) targets.add(name+"/");
        }
        if (toolchain(text)) {
            targets.add("scripts/check-toolchain.ps1");
            inputs.addAll(List.of("global.json","Directory.Packages.props"));
        }
        if (lower.contains("github actions")) targets.add(".github/workflows/");
        if (lower.contains("xunit") && !lower.contains("пакет")) targets.add("tests/Rules/");
        if (lower.contains("покрыти")) inputs.addAll(List.of("tests/","game/","scripts/"));
        if (lower.contains("экспорт") && !toolchain(text)) inputs.add("game/Client/");
        if (targets.contains("game/Client/") || targets.contains("tests/Rules/")) inputs.add("game/Rules/");
        if (targets.contains("tests/Client/")) inputs.addAll(List.of("game/Client/","tests/Rules/"));
        if (targets.contains(".github/workflows/")) inputs.addAll(List.of("scripts/","tools/","tests/","global.json"));
        if (targets.stream().anyMatch(p -> p.endsWith(".csproj") || p.startsWith("tests/") || p.startsWith("game/")))
            inputs.addAll(List.of("global.json","Directory.Packages.props"));
        inputs.removeAll(targets);
        int count=0, bytes=0;
        for (String target:targets) {
            int files = switch (target) {
                case "game/Rules/", "tests/Rules/" -> 2;
                case "game/Client/" -> 4;
                default -> 1;
            };
            count+=files;
            int existing=tree.entrySet().stream().filter(e -> e.getKey().startsWith(target))
                    .mapToInt(e -> e.getValue().getBytes(StandardCharsets.UTF_8).length).sum();
            int typical = target.endsWith(".ps1") || target.startsWith(".github/") ? 5000 : 1600 * files;
            bytes+=Math.max(typical,existing);
        }
        return new Scope(List.copyOf(targets),List.copyOf(inputs),Math.max(1,count),Math.max(1600,bytes));
    }

    private static final Pattern BOUNDARY = Pattern.compile("(?<=[.!?])\\s+(?=[А-ЯЁA-Z])");
    private static final Pattern CONSTRAINT = Pattern.compile("(?iU)^(без|не|нельзя|только|при|если|запрещено)\\b");

    static List<Part> create(JsonNode steps, boolean split) {
        if (!steps.isArray() || steps.isEmpty() || steps.size()>8) throw DevelopmentGit.conflict();
        var result = new ArrayList<Part>();
        for (int i=0; i<steps.size(); i++) {
            String text = steps.get(i).asText().strip();
            if (text.isEmpty()) throw DevelopmentGit.conflict();
            var parts = split ? divide(text) : List.of(text);
            for (int k=0; k<parts.size(); k++) result.add(new Part(i+1,k+1,parts.size(),parts.get(k)));
        }
        return List.copyOf(result);
    }

    // On explicit recovery, refine only untouched steps. Keep the approved step and every earlier position intact.
    static List<Part> refine(JsonNode steps, List<Part> frozen, int turn) {
        if (turn<1 || turn>=frozen.size()) return frozen;
        int current=frozen.get(turn-1).step();
        var result=new ArrayList<Part>();
        frozen.stream().filter(p -> p.step()<=current).forEach(result::add);
        create(steps,true).stream().filter(p -> p.step()>current).forEach(result::add);
        return List.copyOf(result);
    }

    private static List<String> divide(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        // A compatibility check needs a concrete version set first. Keep verification separate.
        if (lower.contains("совместим") && lower.contains("sdk") && lower.contains("godot")
                && lower.contains("пакет") && (lower.contains("закрепить") || lower.contains("зафиксировать"))) {
            return List.of(
                    "Только зафиксируй предложенные версии SDK и пакетов в global.json и Directory.Packages.props. "
                    + "Учитывай доступные версии среды. До проверки совместимость не подтверждена. "
                    + "Проверки, скрипты, README, проекты и CI оставь следующим операциям.",
                    "Добавь воспроизводимую проверку совместимости закреплённых версий с Godot .NET, "
                    + "SDK, шаблонами экспорта и пакетами. Не утверждай, что она уже выполнена.");
        }
        var total=scope(text,Map.of());
        if (total.targets().containsAll(List.of("game/Rules/","game/Client/"))
                && lower.matches("(?s).*(созда|реализ|разработ|добав).*")) {
            return List.of("Реализуй только независимую библиотеку game/Rules по approvedStep. "
                    + "Предоставь публичный интерфейс клиенту, без зависимости от Godot.",
                    "Реализуй только game/Client по approvedStep. Используй уже созданную библиотеку правил и её публичный интерфейс.");
        }
        if (text.length()<180 && total.estimatedFiles()<3 && total.estimatedBytes()<6000) return List.of(text);
        int cut = -1, best=Integer.MAX_VALUE;
        var boundaries = BOUNDARY.matcher(text);
        while (boundaries.find()) {
            int position = boundaries.end();
            String left=text.substring(0,position).strip(),right=text.substring(position);
            if (left.length()<15 || right.length()<15 || CONSTRAINT.matcher(right).find()) continue;
            var first=scope(left,Map.of());
            var second=scope(right,Map.of());
            // Prefer a boundary between independent files. Never schedule a consumer before its producer.
            if (first.inputs().stream().anyMatch(second.targets()::contains)) continue;
            int score=Math.abs(first.estimatedBytes()-second.estimatedBytes()) + Math.abs(left.length()-right.length());
            if (first.targets().stream().anyMatch(second.targets()::contains)) score+=8000;
            if (score<best) { best=score; cut=position; }
        }
        return cut<0 ? List.of(text) : List.of(text.substring(0,cut).strip(),text.substring(cut));
    }

    static String label(java.sql.ResultSet row) throws java.sql.SQLException {
        int turn=row.getInt("dev_turn"), repair=row.getInt("repair_number");
        int step=row.getInt("plan_step"), part=row.getInt("part_index"), total=row.getInt("part_count");
        if (repair>0) return "исправление " + repair + "/2";
        return step==0 ? "шаг " + turn : "шаг " + step + (total>1 ? " · часть " + part + "/" + total : "");
    }
}
