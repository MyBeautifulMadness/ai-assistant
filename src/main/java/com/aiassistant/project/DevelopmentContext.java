package com.aiassistant.project;

import com.aiassistant.context.ChatTokens;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.contracts.llm.Message;
import com.aiassistant.contracts.llm.Role;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Builds one bounded prompt from the allowlisted Git snapshot, never from host paths. */
final class DevelopmentContext {
    static final int MAX_BYTES = 126_000; // leave room for the route identity and fixed Responses schema
    static final int MAX_ROUNDS = 2;
    private final ObjectMapper json;
    private final String system;
    private final int preferredLimit;
    private final int requiredLimit;
    private final int maxBytes;

    record Reading(Map<String,Integer> offsets, String notes, String edit) {
        static final Reading NONE = new Reading(Map.of(),"",null);
        Reading { offsets=Map.copyOf(offsets); }

        Reading focus(String path) {
            var remaining=new TreeMap<>(offsets);
            remaining.remove(path);
            return new Reading(remaining,notes,path);
        }
    }

    record Request(int round, List<String> paths, Reading reading, boolean recovery) {
        static final Request NONE = new Request(0,List.of());
        Request(int round,List<String> paths) { this(round,paths,Reading.NONE); }
        Request(int round,List<String> paths,Reading reading) { this(round,paths,reading,false); }
        Request { paths=List.copyOf(paths); }
        Request refocus(String path, boolean auto) {
            // The edit target has its own slot. Never evict a requested file or reset the round.
            return new Request(round,paths,reading.focus(path),auto);
        }
    }

    record Slice(int start, int end, int total) {}
    record Pressure(String strategy, Map<String,Integer> fileBytes, int originalBytes, int originalTokens,
                    int excessBytes, int excessTokens, Map<String,Slice> slices) {}
    record Report(int bytes, int tokens, int available, List<String> visible, int round, List<String> requested, String focus,
                  Pressure pressure, Pressure refused, List<String> pinned, int maxBytes) {
        Report refused(Pressure attempted) {
            return new Report(bytes,tokens,available,visible,round,requested,focus,pressure,attempted,pinned,maxBytes);
        }
    }
    record Prompt(List<Message> messages, Report report) {}

    static final class Overflow extends ContractException {
        final Pressure pressure;
        Overflow(Pressure pressure) {
            super(new ErrorInfo(ErrorCode.CONTEXT_OVERFLOW,
                    "Обязательные данные не помещаются даже после сжатия. Исходное превышение · "
                    + pressure.excessBytes()+" байт, "+pressure.excessTokens()+" токенов.",false));
            this.pressure=pressure;
        }
    }

    DevelopmentContext(ObjectMapper json, String system, int window) {
        this(json,system,window,MAX_BYTES);
    }

    DevelopmentContext(ObjectMapper json, String system, int window, int maxBytes) {
        if (maxBytes<1 || maxBytes>MAX_BYTES) throw new IllegalArgumentException("Invalid development request size");
        this.maxBytes=maxBytes;
        this.json=json;
        this.system=system;
        this.preferredLimit=window-Math.min(ProjectDeveloper.OUTPUT,window/2);
        this.requiredLimit=window-Math.min(ProjectDeveloper.OUTPUT/2,window/2);
    }

    record Selection(List<String> paths,String edit) {}

    static List<String> requested(JsonNode reply, Map<String,String> tree) {
        return selection(reply,tree,false).paths();
    }

    /** A request cannot be combined with a commit, an owner decision, or an arbitrary filesystem read. */
    static Selection selection(JsonNode reply, Map<String,String> tree,boolean reading) {
        if (!reply.has("requestedFiles")) return new Selection(List.of(),null); // v1
        var paths=reply.path("requestedFiles");
        if (!paths.isArray() || paths.size()>4)
            throw DevelopmentPatch.unsafe("CONTEXT · ожидается массив не более чем из четырёх путей.");
        if (paths.isEmpty()) return new Selection(List.of(),null);
        var note=reply.path("summary").asText();
        if (reply.size()!=4 || !reply.path("summary").isTextual()
                || !note.isEmpty() && (!reading || note.length()>600 || !DevelopmentPatch.safe(note) || note.matches("(?s).*\\p{C}.*"))
                || !reply.path("files").isArray() || !reply.path("files").isEmpty() || !reply.path("blocked").isNull())
            throw DevelopmentPatch.unsafe("CONTEXT · запрос файлов нельзя совмещать с изменениями или остановкой.");
        Set<String> names=new LinkedHashSet<>();
        String edit=null;
        for (var item:paths) {
            String path=item.asText();
            if (path.startsWith("edit:")) {
                if (edit!=null) throw DevelopmentPatch.unsafe("CONTEXT · выберите один файл для правки.");
                edit=path=path.substring(5);
            }
            if (!item.isTextual() || !DevelopmentPatch.writable(path) || !tree.containsKey(path) || !names.add(path))
                throw DevelopmentPatch.unsafe("CONTEXT · нужен уникальный точный путь из доступного дерева Git.");
        }
        return new Selection(List.copyOf(names),edit);
    }

    static Request extend(Request current, List<String> extra, List<String> visible) {
        if (extra.isEmpty() || current.round()>=MAX_ROUNDS || visible.containsAll(extra)) return null;
        Set<String> names=new LinkedHashSet<>(current.paths());
        if (!names.addAll(extra)) return null;
        return new Request(current.round()+1,List.copyOf(names));
    }

    static Request advance(Request current,Selection selection,Report report,String notes) {
        var extra=selection.paths();
        if (current.round()>=MAX_ROUNDS || extra.isEmpty()) return null;
        var offsets=new TreeMap<>(current.reading().offsets());
        String edit=selection.edit()!=null ? selection.edit() : current.reading().edit();
        boolean advanced=edit!=null && !edit.equals(current.reading().edit()) && report.pressure().slices().containsKey(edit);
        for (String path:extra) {
            if (path.equals(edit)) continue;
            Slice s=report.pressure().slices().get(path);
            if (s!=null && s.end()<s.total()) {
                offsets.put(path,s.end());
                advanced=true;
            }
        }
        var next=extend(current,extra,report.visible());
        if (next==null && !advanced) return null;
        if (edit!=null) offsets.remove(edit);
        return new Request(current.round()+1,next==null ? current.paths() : next.paths(),new Reading(offsets,notes,edit));
    }

    static Pressure denied(boolean exhausted,List<String> paths,Map<String,String> tree) {
        return new Pressure(exhausted ? "LIMIT" : "REPEATED",sizes(paths,tree),0,0,0,0,Map.of());
    }

    private static Map<String,Integer> sizes(List<String> paths,Map<String,String> tree) {
        var sizes=new LinkedHashMap<String,Integer>();
        for (String path:paths) sizes.put(path,tree.get(path).getBytes(StandardCharsets.UTF_8).length);
        return sizes;
    }

    Prompt pack(ObjectNode original, Map<String,String> tree, DevelopmentPlan.Scope scope,
                List<String> recent, Request request) {
        var input=original.deepCopy();
        var paths=tree.keySet().stream().sorted().toList();
        input.set("paths",json.valueToTree(paths));
        var files=input.putObject("files");
        input.put("contextRound",request.round());
        if (!request.paths().isEmpty()) input.set("requested",json.valueToTree(request.paths()));
        if (!request.reading().notes().isEmpty()) input.put("readingNotes",request.reading().notes());

        // Keep owner answers, issue, constraints, repository rules and current checks in every variant.
        // Unrelated checks, older details and optional documents can compete for remaining space.
        var docs=input.withObject("/instructions");
        var skills=input.withObject("/skills");
        var plan=input.withObject("/plan");
        var activeSkills=new ArrayList<Runnable>();
        var guidance=new ArrayList<Runnable>();
        var deferred=new ArrayList<Runnable>();
        var optional=new ArrayList<Runnable>();
        String focus=(input.path("step").asText()+" "+input.path("approvedStep").asText()+" "
                +input.path("diagnostics").asText()).toLowerCase(Locale.ROOT);
        if (plan.path("checks").isArray()) {
            var all=plan.path("checks");
            var active=plan.putArray("checks");
            for (var check:all) {
                if (!check.has("step") || check.path("step").asInt()==input.path("stepNumber").asInt()) active.add(check);
            }
            deferred.add(() -> {
                plan.set("checks",all);
                if (!fits(input)) plan.set("checks",active);
            });
        }
        defer(input,plan,"references",deferred);
        defer(input,plan,"risks",deferred);
        boolean testing=focus.matches("(?s).*(тест|провер|допуск|покрыти|coverage|xunit).*");
        String skill=testing ? "testing/SKILL.md" : "godot-development/SKILL.md";
        for (var key:skills.properties().stream().map(Map.Entry::getKey).sorted().toList()) {
            if (key.endsWith(skill)) defer(input,skills,key,activeSkills,requiredLimit);
            else defer(input,skills,key,guidance);
        }
        defer(input,docs,"docs/ARCHITECTURE.md",guidance);
        defer(input,docs,"docs/decisions/0001-prototype.md",optional);
        defer(input,docs,"docs/GDD.md",optional);
        for (String file:request.paths()) {
            if (!tree.containsKey(file) || !DevelopmentPatch.writable(file)) throw DevelopmentGit.conflict();
            files.put(file,tree.get(file));
        }
        var scores=rank(tree,scope,focus,recent);
        // Use exact matches against the immutable allowlist. Diagnostics cannot introduce new paths.
        var pinned=diagnosticPaths(input.path("diagnostics").asText(),tree);
        pinned.forEach(path -> files.put(path,tree.get(path)));
        String target=request.reading().edit();
        if (target!=null) {
            if (!tree.containsKey(target) || !DevelopmentPatch.writable(target)) throw DevelopmentGit.conflict();
            files.put(target,tree.get(target));
            input.put("editFile",target);
        }
        if (target==null && !pinned.isEmpty()) target=pinned.getFirst();
        if (target==null && !request.paths().isEmpty()) {
            String task=input.path("step").asText();
            target=paths.stream().filter(p -> task.contains(p) && DevelopmentPatch.writable(p)
                            && !request.reading().offsets().containsKey(p))
                    .max(Comparator.comparingInt(scores::get))
                    .orElse(null);
        }
        boolean inferred=target!=null && !files.has(target);
        if (inferred) files.put(target,tree.get(target));
        Pressure pressure;
        try {
            pressure=fitRequired(input,files,tree,request,scores,target,pinned);
        } catch (Overflow e) {
            if (!inferred) throw e;
            // A hint cannot prevent reading the files explicitly requested by the developer.
            files.removeAll();
            input.remove("readOnly");
            request.paths().forEach(p -> files.put(p,tree.get(p)));
            target=null;
            pressure=fitRequired(input,files,tree,request,scores,null,pinned);
        }
        var partial=pressure.slices();
        var order=paths.stream().filter(p -> !files.has(p) && !partial.containsKey(p))
                .sorted(Comparator.comparingInt((String p) -> scores.get(p)).reversed().thenComparing(p -> p)).toList();
        // Keep the method for this step before inferred dependencies can crowd it out.
        activeSkills.forEach(Runnable::run);
        for (var path:order) if (scores.get(path)>=140) include(input,files,path,tree.get(path),requiredLimit);
        guidance.forEach(Runnable::run);
        for (var path:order) if (scores.get(path)>=60 && scores.get(path)<140)
            include(input,files,path,tree.get(path),preferredLimit);
        deferred.forEach(Runnable::run);
        for (var path:order) if (scores.get(path)<60) include(input,files,path,tree.get(path),preferredLimit);
        optional.forEach(Runnable::run);
        var messages=messages(input);
        var visible=files.properties().stream().map(Map.Entry::getKey).toList();
        return new Prompt(messages,new Report(bytes(messages),tokens(messages),tree.size(),visible,request.round(),
                request.paths(),target,pressure,null,pinned,maxBytes));
    }

    static List<String> diagnosticPaths(String diagnostics,Map<String,String> tree) {
        var found=new LinkedHashSet<String>();
        var names=java.util.regex.Pattern.compile("[A-Za-z0-9_./-]+").matcher(diagnostics);
        while (names.find()) {
            String path=names.group();
            if (path.endsWith(".")) path=path.substring(0,path.length()-1);
            if (tree.containsKey(path) && DevelopmentPatch.writable(path)) found.add(path);
        }
        return List.copyOf(found);
    }

    private Pressure fitRequired(ObjectNode input,ObjectNode files,Map<String,String> tree,Request request,
                                 Map<String,Integer> scores,String target,List<String> pinned) {
        var sizes=sizes(files.properties().stream().map(Map.Entry::getKey).toList(),tree);
        var original=messages(input);
        int size=bytes(original), estimate=tokens(original);
        int overBytes=Math.max(0,size-maxBytes), overTokens=Math.max(0,estimate-requiredLimit);
        if (overBytes==0 && overTokens==0) return new Pressure("FULL",sizes,size,estimate,0,0,Map.of());

        // approvedStep and step already contain the complete current assignment. Never trim
        // issue, rules, owner answers, boundaries, current checks or repair diagnostics.
        if (!input.path("approvedStep").asText().isBlank()) input.withObject("/plan").remove("steps");
        if (input.path("advice").isArray()) {
            var advice=input.path("advice");
            var unique=input.putArray("advice");
            var seen=new HashSet<JsonNode>();
            for (var entry:advice) if (seen.add(entry)) unique.add(entry);
        }
        if (fits(input,requiredLimit)) return new Pressure("COMPACT",sizes,size,estimate,overBytes,overTokens,Map.of());

        // Reserve a complete edit target first. Keep a usable preview of every other source,
        // then promote related files and divide the remaining space among the partial reads.
        var lengths=new LinkedHashMap<String,Integer>();
        for (String path:request.paths()) {
            if (pinned.contains(path)) continue;
            String text=tree.get(path);
            int total=text.codePointCount(0,text.length());
            int start=request.reading().offsets().getOrDefault(path,0);
            if (start<0 || start>0 && start>=total) throw DevelopmentGit.conflict();
            lengths.put(path,total);
        }
        var whole=new HashSet<String>();
        var priority=lengths.keySet().stream().filter(p -> !request.reading().offsets().containsKey(p))
                .sorted(Comparator.comparing((String p) -> !p.equals(target))
                        .thenComparing(p -> target==null || !parent(p).equals(parent(target)))
                        .thenComparing(Comparator.comparingInt((String p) -> scores.get(p)).reversed())).toList();
        for (String path:priority) {
            if (lengths.get(path)<=128) continue;
            whole.add(path);
            slice(input,files,tree,request,lengths,whole,path.equals(target) ? 128 : 1024);
            if (!fits(input,requiredLimit)) whole.remove(path);
        }
        int low=128,high=Math.max(128,lengths.values().stream().mapToInt(Integer::intValue).max().orElse(0));
        int best=0;
        while (low<=high) {
            int mid=(low+high)>>>1;
            slice(input,files,tree,request,lengths,whole,mid);
            if (fits(input,requiredLimit)) {
                best=mid;
                low=mid+1;
            } else high=mid-1;
        }
        if (best==0) throw new Overflow(new Pressure("STOP",sizes,size,estimate,overBytes,overTokens,Map.of()));
        var ranges=slice(input,files,tree,request,lengths,whole,best);
        return new Pressure("SLICES",sizes,size,estimate,overBytes,overTokens,ranges);
    }

    private static String parent(String path) { return path.substring(0,path.lastIndexOf('/')+1); }

    private Map<String,Slice> slice(ObjectNode input,ObjectNode files,Map<String,String> tree,Request request,
                                    Map<String,Integer> lengths,Set<String> whole,int allowance) {
        files.remove(lengths.keySet());
        var ranges=new LinkedHashMap<String,Slice>();
        var fragments=input.putObject("readOnly");
        for (String path:lengths.keySet()) {
            String text=tree.get(path);
            int start=request.reading().offsets().getOrDefault(path,0);
            int total=lengths.get(path);
            int end=whole.contains(path) ? total : Math.min(start+allowance,total);
            if (start==0 && end==total) files.put(path,text);
            else {
                var part=new Slice(start,end,total);
                ranges.put(path,part);
                fragments.putObject(path).put("start",start).put("end",end).put("total",total)
                        .put("text",text.substring(text.offsetByCodePoints(0,start),text.offsetByCodePoints(0,end)));
            }
        }
        return ranges;
    }

    static Map<String,Integer> rank(Map<String,String> tree, DevelopmentPlan.Scope scope,
                                    String focus,List<String> recent) {
        var score=new HashMap<String,Integer>();
        boolean coverage=focus.contains("покрыти") || focus.contains("coverage") || focus.contains("coverlet");
        boolean admission=focus.contains("допуск") || focus.contains("admission");
        boolean collectionFailure=focus.contains("coverage:") && !focus.contains("uncovered:");
        boolean missingLines=focus.contains("uncovered:");
        boolean ci=focus.contains("github actions") || focus.matches("(?s).*\\bci\\b.*");
        for (var path:tree.keySet()) {
            String name=path.toLowerCase(Locale.ROOT);
            String base=name.substring(name.lastIndexOf('/')+1);
            int value=switch (scope.priority(path)) {case -2 -> 95; case -1 -> 35; default -> 0;};
            if (focus.contains(name)) value+=300;
            else if (focus.contains(base)) value+=180;
            if (missingLines) {
                if (name.startsWith("game/") && focus.contains(name)) value+=1200;
                if (name.startsWith("tests/") && !name.endsWith(".md")) {
                    if (name.startsWith("tests/client/") && focus.contains("game/client/")
                            || name.startsWith("tests/rules/") && focus.contains("game/rules/")) value+=850;
                    else if (name.endsWith(".cs") || name.endsWith(".gd")) value+=400;
                }
            } else if (collectionFailure) {
                if (name.equals("scripts/collect-coverage.py")) value+=800;
                if (name.equals("game/client/main.cs") || name.equals("game/client/client.csproj")
                        || name.startsWith("tests/client/") && name.contains("coverage")) value+=630;
                if (name.equals("tests/prepare_admission_fixture.py")) value+=420;
            }
            if (coverage && (name.contains("coverage") || name.contains("coverlet")))
                value+=name.startsWith("scripts/") || name.startsWith("tools/") ? 170 : 70;
            if (ci && (name.startsWith(".github/workflows/") || name.startsWith("scripts/"))) value+=55;
            if (admission && (name.startsWith(".github/workflows/") || name.contains("admission"))) value+=330;
            if (admission && name.equals("tests/test_coverage_gate.py")) value+=160;
            if (focus.contains("экспорт") && name.contains("export")) value+=95;
            if (name.endsWith(".csproj") || name.equals("global.json") || name.endsWith(".props")) value+=15;
            int index=recent.indexOf(path);
            if (index>=0) value+=Math.max(15,35-index);
            score.put(path,value);
        }
        // Bounded one-hop references from the strongest candidates. No recursive loading.
        var roots=score.entrySet().stream().filter(e -> e.getValue()>=90)
                .sorted(Map.Entry.<String,Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .limit(6).map(Map.Entry::getKey).toList();
        for (var root:roots) {
            String text=tree.get(root);
            for (var path:tree.keySet()) {
                if (path.equals(root)) continue;
                String base=path.substring(path.lastIndexOf('/')+1);
                if (text.contains(path) || text.contains(base)) score.merge(path,65,Integer::sum);
            }
        }
        return score;
    }

    private void defer(ObjectNode input,ObjectNode section,String key,List<Runnable> deferred) {
        defer(input,section,key,deferred,preferredLimit);
    }

    private void defer(ObjectNode input,ObjectNode section,String key,List<Runnable> deferred,int limit) {
        var value=section.remove(key);
        if (value==null) return;
        deferred.add(() -> {
            section.set(key,value);
            if (!fits(input,limit)) section.remove(key);
        });
    }

    private void include(ObjectNode input,ObjectNode files,String path,String text,int limit) {
        files.put(path,text);
        if (!fits(input,limit)) files.remove(path);
    }

    private List<Message> messages(ObjectNode input) {
        return List.of(new Message(Role.SYSTEM,system,List.of(),null),new Message(Role.USER,input.toString(),List.of(),null));
    }

    private int bytes(List<Message> messages) {
        return json.valueToTree(messages).toString().getBytes(StandardCharsets.UTF_8).length;
    }

    private int tokens(List<Message> messages) {
        return ChatTokens.framing(true)+messages.stream().mapToInt(ChatTokens::message).sum();
    }

    private boolean fits(ObjectNode input) { return fits(input,preferredLimit); }

    private boolean fits(ObjectNode input,int limit) {
        var msgs=messages(input);
        return bytes(msgs)<=maxBytes && tokens(msgs)<=limit;
    }
}
