package com.aiassistant.project;

import com.aiassistant.contracts.common.ContractException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

class BacklogIdeaTest {
    private final ObjectMapper json=new ObjectMapper();
    private final String answer="""
            {"title":"Проверить цену маршрута","goal":"Показать игроку стоимость маршрута до хода.",
            "criteria":["Пустая клетка отображает цену.","Путь через стену недоступен."],"blockedBy":[5],
            "reason":"В правилах описано перемещение.","source":"docs/GDD.md","parts":2}
            """;
    private BacklogIdea parse(String reply) {
        var input=json.createObjectNode();
        input.putObject("documents").put("docs/GDD.md","Ход");
        var issues=input.putArray("issues");
        issues.addObject().put("number",5).put("decision","APPROVED");
        issues.addObject().put("number",6).put("decision","REJECTED");
        return BacklogIdea.parse(json,reply,input);
    }
    @Test
    void publicTextIsLimitedAndMatchingIgnoresCodesAndOrder() {
        var idea=parse(answer);
        assertThat(idea.overlaps("[G40] Проверить цену маршрута!")).isTrue();
        assertThat(idea.overlaps("Реализовать здоровье бойцов")).isFalse();
        assertThat(idea.body()).contains("## Критерии готовности","- [ ]","#5")
                .doesNotContain(idea.reason(),idea.source());
        assertThat(parse("{}")).isNull();
    }

    @Test
    void rejectsInventedEvidenceInvalidDependenciesAndInjectedContent() {
        for (String bad:List.of(answer+"{}",answer.replace("[5]","[7]"),answer.replace("[5]","[6]"),
                answer.replace("[5]","[5,5]"),answer.replace("docs/GDD.md","docs/Fake.md"),
                answer.replace("\"parts\":2","\"parts\":2,\"parts\":3"),answer.replace("до хода.","@someone"),
                answer.replace("до хода.","ghp_abc"),answer.replace("до хода.","https://example.com"),
                answer.replace("до хода.","\\n/approve 1"),answer.replace("до хода.","- [ ] подмена"),
                answer.replace("Путь через стену недоступен.","Пустая клетка отображает цену."))) {
            assertThatThrownBy(()->parse(bad)).as(bad).isInstanceOf(ContractException.class);
        }
    }
}
