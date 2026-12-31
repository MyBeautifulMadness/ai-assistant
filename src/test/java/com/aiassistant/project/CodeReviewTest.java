package com.aiassistant.project;

import com.aiassistant.budget.PlanRouting;
import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class CodeReviewTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String PATH="game/Rules/A.cs";
    private static final String OK="""
            {"evidence":[{"n":1,"path":"game/Rules/A.cs","line":2,"reason":"Проверка границы"}],
             "findings":[],"limitation":null}
            """;
    private static final String DEFECT="""
            {"evidence":[],"findings":[{"severity":"MAJOR","path":"game/Rules/A.cs","line":2,
             "problem":"Нулевой ввод приводит к сбою","fix":"Проверить ноль","test":"Добавить нулевой ввод"}],"limitation":null}
            """;

    private CodeReview reviewer() {
        var target=new DevelopmentGit.Target(UUID.randomUUID(),1,1,1,"a".repeat(40),"b".repeat(40));
        var sources=JSON.createObjectNode();
        sources.putObject("skills").put(ProjectSources.REVIEW_SKILL,"Проверь код");
        var issue=JSON.createObjectNode().put("title","Границы");
        issue.putArray("criteria").add("Ноль");
        return new CodeReview(JSON,32768,target,issue,JSON.createObjectNode(),sources,"xUnit OK","sha256:test","[]");
    }

    private JsonNode validate(String reply) {
        return CodeReview.validate(JSON,reply,new CodeReview.Part(List.of(),List.of(
                new CodeReview.Fragment(PATH,"old",1,"previous"),
                new CodeReview.Fragment(PATH,"new",2,"current\n  \n"))),1);
    }

    @Test void onlyAstraCanReviewTheSolRoute() {
        assertThat(PlanRouting.planPurpose("REVIEW",null)).isEqualTo(Purpose.REVIEW);
        assertThat(PlanRouting.planningRoute(Purpose.REVIEW,true))
                .isEqualTo(PlanRouting.planningRoute(Purpose.PLAN_REVIEW_ASTRA,true))
                .isNotEqualTo(PlanRouting.planningRoute(Purpose.DEVELOPMENT,true));
    }

    @Test void allPartsAndPositiveEvidenceRequiredEvenWithoutDefects() {
        var ok=validate(OK);
        var defect=validate(DEFECT);
        assertThat(CodeReview.decide(List.of(ok),2,1).verdict()).isEqualTo("MORE");
        assertThat(CodeReview.decide(List.of(ok),1,2).missing()).containsExactly(2);
        assertThat(CodeReview.decide(List.of(ok),1,2).verdict()).isEqualTo("OWNER");
        assertThat(CodeReview.decide(List.of(validate(OK.replace("null","\"Нужна проверка CI\""))),1,1).verdict()).isEqualTo("OWNER");
        var changes=CodeReview.decide(List.of(defect,ok),2,1);
        assertThat(changes.verdict()).isEqualTo("CHANGES");
        assertThat(changes.feedback()).contains(PATH+":2","MAJOR","Добавить нулевой ввод");
        assertThat(CodeReview.decide(List.of(validate(DEFECT.replace("MAJOR","MINOR")),ok),2,1).verdict()).isEqualTo("APPROVED");
        assertThat(CodeReview.decide(List.of(ok),1,1).verdict()).isEqualTo("APPROVED");
    }

    @Test void noInventedReferencesHiddenLinesOrModelDecisions() {
        for (String invalid : List.of(OK+"{}", OK.replace(PATH,"../other.cs"),
                OK.replace("\"n\":1","\"n\":2"),OK.replace("\"n\":1","\"n\":1,\"n\":1"),
                OK.replace(":2",":1"),OK.replace(":2",":3"),OK.replace(":2",":4"),
                OK.replace("null","false"),OK.replace("\"findings\"","\"approved\":true,\"findings\""),
                DEFECT.replace("MAJOR","LOW"),DEFECT.replace("Добавить нулевой ввод",""),
                DEFECT.replace("Проверить ноль","line\\nother"))) {
            assertThatThrownBy(() -> validate(invalid)).isInstanceOf(ContractException.class);
        }
    }

    @Test void splitsByWholeLinesAndBindsAllPartsToTheSameInputs() {
        String body="class Test { int i = 1; }\n".repeat(2350);
        var diff=new DevelopmentGit.Diff(Map.of(PATH,"old"),Map.of(PATH,body));
        var batch=reviewer().prepare(diff);
        assertThat(batch.parts().size()).isBetween(2,8);
        var copy=new StringBuilder();
        for (var part : batch.parts()) {
            assertThat(JSON.valueToTree(part.messages()).toString().getBytes(StandardCharsets.UTF_8).length)
                    .isLessThanOrEqualTo(DevelopmentContext.MAX_BYTES);
            for (var f : part.files()) if (f.side().equals("new")) {
                assertThat(f.start()).isEqualTo(1+(int)copy.toString().lines().count());
                copy.append(f.text());
            }
        }
        assertThat(copy.toString()).isEqualTo(body);
        assertThat(reviewer().prepare(diff).fingerprint()).isEqualTo(batch.fingerprint());
        assertThat(reviewer().prepare(new DevelopmentGit.Diff(Map.of(),Map.of(PATH,"new"))).fingerprint())
                .isNotEqualTo(batch.fingerprint());
        assertThatThrownBy(() -> reviewer().prepare(new DevelopmentGit.Diff(Map.of(),Map.of(PATH,"x".repeat(64000)))))
                .isInstanceOf(ContractException.class);
    }
}
