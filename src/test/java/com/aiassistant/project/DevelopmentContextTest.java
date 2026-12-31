package com.aiassistant.project;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.aiassistant.project.DevelopmentContext.Request;
import static org.assertj.core.api.Assertions.*;

class DevelopmentContextTest {
    private final ObjectMapper json=new ObjectMapper();
    private final DevelopmentPlan.Scope scope=new DevelopmentPlan.Scope(List.of(),List.of(),1,1600);
    private final DevelopmentContext builder=new DevelopmentContext(json,"system",32768);

    @Test
    void realCoverageFailureTakesPriorityOverAdmissionWorkflowAndRecentDocs() {
        var source=json.createObjectNode().put("step","Исправь сбор покрытия scripts/collect-coverage.py")
                .put("approvedStep","Подготовь допуск GitHub Actions")
                .put("diagnostics","COVERAGE: 11/51 < 70%. Uncovered: game/Client/Main.cs:40,41")
                .put("stepNumber",8);
        source.putObject("instructions");
        source.putObject("skills");
        source.putObject("plan").putArray("checks");
        var tree=Map.of("tests/pr-admission.md","a".repeat(35000),".github/workflows/pr.yml","b".repeat(30000),
                "game/Client/Main.cs","c".repeat(3000),"tests/Client/check_scene_coverage.gd","d".repeat(2500),
                "scripts/collect-coverage.py","e".repeat(6200),"tests/Client/CoverageExit.cs","f".repeat(400));
        var result=builder.pack(source,tree,scope,List.of("tests/pr-admission.md"),Request.NONE);
        assertThat(result.report().visible()).contains("scripts/collect-coverage.py","game/Client/Main.cs",
                "tests/Client/check_scene_coverage.gd","tests/Client/CoverageExit.cs");
    }

    @Test
    void includesBothCoverageScriptsAndTestingSkillBeforeUnrelatedFilesWithoutPathHints() throws Exception {
        var source=json.createObjectNode().put("step","В CI пересчитывать покрытие").put("stepNumber",6);
        source.putObject("instructions").put("AGENTS.md","правила").put("docs/GDD.md","г".repeat(31000));
        source.putObject("skills").put("testing/SKILL.md","check".repeat(600));
        source.putObject("plan").putArray("checks").addObject().put("step",6).put("name","target");
        source.withArray("/plan/checks").addObject().put("step",1).put("name","я".repeat(30000));
        var tree=Map.of("game/Other.cs","a".repeat(39500),"scripts/collect-coverage.py","x".repeat(6000),
                "scripts/merge-coverage.cs","b".repeat(14000));
        var result=builder.pack(source,tree,scope,List.of(),Request.NONE);
        assertThat(result.report().visible()).containsExactly("scripts/collect-coverage.py","scripts/merge-coverage.cs");
        assertThat(result.report().bytes()).isLessThanOrEqualTo(63000);
        var input=json.readTree(result.messages().getLast().getContent());
        assertThat(input.at("/instructions/AGENTS.md").asText()).isEqualTo("правила");
        assertThat(input.path("skills").has("testing/SKILL.md")).isTrue();
        assertThat(input.at("/plan/checks").size()).isOne();
        assertThat(input.at("/plan/checks/0/name").asText()).isEqualTo("target");
        assertThat(input.path("paths").size()).isEqualTo(3);
        assertThat(source.at("/plan/checks").size()).isEqualTo(2);
        result.report().visible().forEach(path -> assertThat(input.path("files").path(path).asText()).isEqualTo(tree.get(path)));
    }

    @Test
    void preservesActiveSkillWithFourPinnedSourcesEvenWhenAHighRankingDependencyWouldDisplaceIt() throws Exception {
        var input=json.createObjectNode().put("step","Проверка покрытия в CI");
        input.putObject("skills").put(".agents/skills/testing/SKILL.md","проверка".repeat(220));
        var tree=Map.of("scripts/a.py","a".repeat(14000),"scripts/b.cs","a".repeat(14000),
                "README.md","a".repeat(14000),"scripts/check.ps1","a".repeat(14000),
                "scripts/coverage.py","a".repeat(5000));
        var required=List.of("scripts/a.py","scripts/b.cs","README.md","scripts/check.ps1");
        var result=builder.pack(input,tree,scope,List.of(),new Request(2,required));
        var body=json.readTree(result.messages().getLast().getContent());
        assertThat(body.path("skills").has(".agents/skills/testing/SKILL.md")).isTrue();
        assertThat(result.report().visible()).containsExactlyElementsOf(required);
        assertThat(result.report().bytes()).isLessThanOrEqualTo(63000);
    }

    @Test
    void prioritizesDirectReferencesAndRecentChangesWithoutFollowingTransitiveDependencies() {
        var tree=Map.of("game/Main.cs","A.cs","game/A.cs","B.cs","game/B.cs","old","tests/Recent.cs","new");
        var ranks=DevelopmentContext.rank(tree,scope,"game/main.cs",List.of("tests/Recent.cs"));
        assertThat(ranks.get("game/Main.cs")).isGreaterThan(ranks.get("game/A.cs"));
        assertThat(ranks.get("game/A.cs")).isGreaterThan(ranks.get("tests/Recent.cs"));
        assertThat(ranks.get("tests/Recent.cs")).isGreaterThan(ranks.get("game/B.cs"));
    }

    @Test
    void expandsInputOnlyForImportantOrRequiredFilesAndRejectsImpossibleSets() {
        var context=new DevelopmentContext(json,"system",16000);
        var tree=Map.of("game/A.cs","a ".repeat(8700),"game/B.cs","б".repeat(31500));
        var original=json.createObjectNode();
        assertThat(context.pack(original,tree,scope,List.of(),Request.NONE).report().visible()).isEmpty();
        var report=context.pack(original,tree,scope,List.of(),new Request(1,List.of("game/A.cs"))).report();
        assertThat(report.tokens()).isBetween(8001,16000-6144);
        assertThat(report.visible()).containsExactly("game/A.cs");
        var impossible=original.deepCopy().put("issue","и".repeat(32000));
        assertThatThrownBy(() -> context.pack(impossible,tree,scope,List.of(),new Request(1,List.of("game/B.cs"))))
                .isInstanceOfSatisfying(DevelopmentContext.Overflow.class,e -> {
                    assertThat(e.getError().getCode()).isEqualTo(ErrorCode.CONTEXT_OVERFLOW);
                    assertThat(e.pressure.excessBytes()).isGreaterThan(0);
                    assertThat(e.pressure.fileBytes()).containsEntry("game/B.cs",63000);
                    assertThat(e.pressure.strategy()).isEqualTo("STOP");
                });
    }

    @Test
    void trimsRedundantStepsBeforeSplittingRequiredSources() throws Exception {
        var input=json.createObjectNode().put("step","Допуск").put("approvedStep","Полное поручение")
                .put("diagnostics","failed test").put("issue","must keep");
        input.putArray("answers").add("owner decision");
        input.putObject("instructions").put("AGENTS.md","rules");
        var plan=input.putObject("plan").put("outside","restricted");
        plan.putArray("steps").add("past".repeat(2000)).add("Полное поручение");
        plan.putArray("checks").add("required");
        var tree=Map.of("tests/admission.md","x ".repeat(11000),"scripts/test.py","abc".repeat(11500));
        var prompt=builder.pack(input,tree,scope,List.of(),new Request(1,List.of("tests/admission.md","scripts/test.py")));
        var report=prompt.report();
        assertThat(report.pressure().strategy()).isEqualTo("COMPACT");
        assertThat(report.pressure().excessBytes()).isPositive();
        assertThat(report.visible()).containsExactlyInAnyOrderElementsOf(tree.keySet());
        var body=json.readTree(prompt.messages().getLast().getContent());
        assertThat(body.at("/plan/steps").isMissingNode()).isTrue();
        assertThat(body.toString()).contains("must keep","owner decision","Полное поручение","restricted",
                "failed test","required","AGENTS.md");
        assertThat(report.bytes()).isLessThanOrEqualTo(63000);
    }

    @Test
    void continuesUnicodeFragmentsAcrossRoundTripAndCannotOverwriteThem() throws Exception {
        String path="tests/huge.md";
        String value="🎲🧩".repeat(7900);
        var tree=Map.of(path,value);
        var input=json.createObjectNode().put("issue","з".repeat(1600));
        var first=new Request(1,List.of(path));
        var prompt=builder.pack(input,tree,scope,List.of(),first);
        var report=prompt.report();
        assertThat(report.pressure().strategy()).isEqualTo("SLICES");
        assertThat(report.visible()).doesNotContain(path);
        assertThat(report.bytes()).isLessThanOrEqualTo(63000);
        assertThat(report.tokens()).isLessThanOrEqualTo(32768-6144);
        var page=json.readTree(prompt.messages().getLast().getContent()).path("readOnly").path(path);
        int end=page.path("end").asInt();
        assertThat(page.path("text").asText()).isEqualTo(value.substring(0,value.offsetByCodePoints(0,end)));
        assertThat(end).isBetween(128,15799);
        var reply=request(path).put("summary","Сверить итог");
        var next=DevelopmentContext.advance(first,DevelopmentContext.requested(reply,tree,true),report,"Сверить итог");
        var restored=json.readValue(json.writeValueAsBytes(next),Request.class);
        var second=builder.pack(input,tree,scope,List.of(),restored);
        var body=json.readTree(second.messages().getLast().getContent());
        assertThat(body.path("readingNotes").asText()).isEqualTo("Сверить итог");
        assertThat(body.path("readOnly").path(path).path("start").asInt()).isEqualTo(end);
        assertThat(DevelopmentContext.advance(restored,List.of(path),second.report(),"")).isNull();
        assertThatThrownBy(() -> DevelopmentPatch.parse(json,
                "{\"summary\":\"change\",\"blocked\":null,\"files\":[{\"path\":\"tests/huge.md\",\"content\":\"replacement\"}]}",
                tree,second.report().visible())).hasMessageContaining("HIDDEN");
        assertThatThrownBy(() -> DevelopmentContext.requested(request(path).put("summary","bad\nnotes"),tree,true))
                .isInstanceOf(ContractException.class);
    }

    @Test
    void requestsMustBeSeparateBoundedAndExact() {
        var tree=Map.of("game/A.cs","source","game/../outside.cs","invalid");
        assertThat(DevelopmentContext.requested(json.createObjectNode(),tree)).isEmpty();
        assertThat(DevelopmentContext.requested(request("game/A.cs"),tree)).containsExactly("game/A.cs");
        for (var reply:List.of(request("game/A.cs","game/A.cs"),request("game/a.cs"),request(".env"),
                request("game/../outside.cs"), request("game/A.cs").put("summary","commit"),
                request("game/A.cs").put("blocked","stop"),request("game/A.cs").put("requestedFiles","game/A.cs"),
                request("game/A.cs").put("extra","unexpected"),request("a","b","c","d","e"))) {
            assertThatThrownBy(() -> DevelopmentContext.requested(reply,tree))
                    .isInstanceOfSatisfying(ContractException.class,e -> assertThat(e.getError().getCode()).isEqualTo(ErrorCode.PATCH_UNSAFE));
        }
    }

    private ObjectNode request(String... names) {
        var reply=json.createObjectNode().put("summary","").putNull("blocked");
        reply.putArray("files");
        return reply.set("requestedFiles",json.valueToTree(names));
    }

    @Test
    void keepsPreviousRequestsAndStopsIfNoNewInputOrAfterTwoRounds() {
        var first=DevelopmentContext.extend(Request.NONE,List.of("A"),List.of("B"));
        assertThat(DevelopmentContext.extend(first,List.of("A"),List.of("A"))).isNull();
        assertThat(DevelopmentContext.extend(first,List.of("B"),List.of("A","B"))).isNull();
        var second=DevelopmentContext.extend(first,List.of("B"),List.of("A"));
        assertThat(second).isEqualTo(new Request(2,List.of("A","B")));
        assertThat(DevelopmentContext.extend(second,List.of("C"),List.of("A","B"))).isNull();
    }
}
