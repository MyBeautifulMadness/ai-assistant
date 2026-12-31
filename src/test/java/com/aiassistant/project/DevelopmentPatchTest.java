package com.aiassistant.project;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class DevelopmentPatchTest {
    private final ObjectMapper json = new ObjectMapper();
    private final String file = "game/Rules/Unit.cs";
    private final Map<String,String> current = Map.of(file,"old\n");

    private String patch(String path, String content) {
        var reply = json.createObjectNode().put("summary","Проверка").putNull("blocked");
        reply.putArray("files").addObject().put("path",path).put("content",content);
        return reply.toString();
    }

    @Test
    void rejectsPathsOutsideTheSourcePolicyAndCredentialLikeText() {
        for (String path : List.of("../game/X.cs", "game/../Bad.cs", "game/.git/Bad.cs", "game/Bad.cs:ads",
                "game/COn.cs","game/obj/tmp.cs","game/AGENTS.md","tools/SKILL.md","tests/.env",
                "/game/X.cs","C:\\game\\X.cs","game/Rules//test.cs","game/Bad.cs.exe",".github/other/file.yml",
                ".git/hooks/pre-commit","game/.github/file.cs","game/Rules/NUL.cs","game/.config/settings.json")) {
            assertThatThrownBy(() -> parse(patch(path,"new"))).as(path).isInstanceOf(ContractException.class);
        }
        assertThatThrownBy(() -> parse(patch(file,"ghp_"+"x".repeat(36)))).isInstanceOf(ContractException.class);
        assertThatThrownBy(() -> parse(patch(file,"x".repeat(40001)))).isInstanceOf(ContractException.class);
    }

    @Test
    void refusesHiddenOverwritesNoOpsDuplicatePathsAndExtraOperations() {
        assertThatThrownBy(() -> DevelopmentPatch.parse(json,patch(file,"new"),current,List.of()))
                .isInstanceOf(ContractException.class);
        assertThatThrownBy(() -> parse(patch(file,"old"))).isInstanceOf(ContractException.class);
        assertThatThrownBy(() -> parse(patch(file,"x").replaceFirst("\\{","{\"command\":\"run\",")))
                .isInstanceOf(ContractException.class);
        assertThatThrownBy(() -> parse(patch(file,"x").replaceFirst("\\{","{\"summary\":\"other\",")))
                .isInstanceOf(ContractException.class);
        assertThatThrownBy(() -> parse(patch(file,"x").replace("}]","},{\"path\":\"game/rules/unit.cs\",\"content\":\"y\"}]")))
                .isInstanceOf(ContractException.class);
        assertThat(parse(patch(file,"changed\r\n")).changes()).containsEntry(file,"changed\n");
        assertThat(parse(patch(".github/workflows/build.yml","name: CI")).changes()).hasSize(1);
    }

    private DevelopmentPatch parse(String content) {
        return DevelopmentPatch.parse(json,content,current,List.of(file));
    }

    @Test
    void givesActionableFeedbackWithoutEchoingTheRejectedPatch() {
        for (var entry : Map.of("JSON",patch(file,"text")+" {}","SCHEMA",patch(file,"text").replace(",\"blocked\":null",""),
                "EXTENSION",patch("tools/private_name.toml","private_text"),
                "BYTES",patch(file,"ф".repeat(20000)), "UNCHANGED",patch(file,"old")).entrySet()) {
            var failure=catchThrowableOfType(ContractException.class, () -> parse(entry.getValue()));
            assertThat(failure.getError().getCode()).isEqualTo(ErrorCode.PATCH_REJECTED);
            assertThat(failure.getMessage()).startsWith(entry.getKey()).doesNotContain("private_name","private_text","ффф");
            if (entry.getKey().equals("BYTES")) assertThat(failure.getMessage()).contains("№1","40001","40000");
        }
    }

    @Test
    void securityAndExplicitStopsTakePrecedenceOverCorrections() throws Exception {
        String secret="ghp_"+"x".repeat(36);
        var multi=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(patch(file,"old"));
        multi.withArray("files").addObject().put("path","tools/X.ps1").put("content",secret);
        for (String text : List.of(multi.toString(),patch("../x.txt","test"),patch("game/.git/hidden.cs","x"))) {
            var failure=catchThrowableOfType(ContractException.class, () -> parse(text));
            assertThat(failure.getError().getCode()).isEqualTo(ErrorCode.PATCH_UNSAFE);
            assertThat(failure.getMessage()).doesNotContain(secret,"hidden.cs");
        }
        assertThat(DevelopmentPatch.blocked(json.readTree("{\"summary\":\"\",\"files\":[],\"blocked\":\"Нужно решение\"}")))
                .isEqualTo("Нужно решение");
        assertThatThrownBy(() -> DevelopmentPatch.blocked(multi.put("blocked","stop"))).hasMessageStartingWith("BLOCKED");
    }
}
