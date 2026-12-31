package com.aiassistant.project;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DevelopmentPlanTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void separatesProducerAndConsumerAndRefinesOnlyFutureWork() {
        var steps=json.createArrayNode().add("Создать game/Rules и game/Client.")
                .add("Создать game/Client и game/Rules.");
        var frozen=DevelopmentPlan.create(steps,false);
        var refined=DevelopmentPlan.refine(steps,frozen,1);
        assertThat(refined).hasSize(3).startsWith(frozen.getFirst());
        var producer=DevelopmentPlan.scope(refined.get(1).focus(),java.util.Map.of());
        var client=DevelopmentPlan.scope(refined.get(2).focus(),java.util.Map.of());
        assertThat(producer.targets()).containsExactly("game/Rules/");
        assertThat(client.inputs()).contains("game/Rules/","global.json","Directory.Packages.props");
        assertThat(client.priority("game/Client/Main.cs")).isLessThan(client.priority("game/Rules/Unit.cs"));
        assertThat(client.priority("game/Rules/Unit.cs")).isLessThan(client.priority("README.md"));
        assertThat(DevelopmentPlan.refine(steps,refined,3)).isEqualTo(refined);
    }

    @Test
    void estimatesUtf8AndKeepsTheVersionFilesInScope() {
        var scope=DevelopmentPlan.scope("Добавь проверку совместимости Godot и SDK.",
                java.util.Map.of("scripts/check-toolchain.ps1","я".repeat(3000)));
        assertThat(scope.estimatedFiles()).isOne();
        assertThat(scope.estimatedBytes()).isEqualTo(6000);
        assertThat(scope.inputs()).containsExactly("global.json","Directory.Packages.props");
    }

    @Test
    void versionPinningAndVerificationAreDistinctWithoutChangingThePlan() {
        String step = "Проверить совместимость Godot 4.8 .NET и SDK 10.0.405 с пакетами. Закрепить версии.";
        var steps = json.createArrayNode().add(step).add("Собрать клиент.");
        var parts = DevelopmentPlan.create(steps,true);
        assertThat(parts).extracting(DevelopmentPlan.Part::step).containsExactly(1,1,2);
        assertThat(parts.getFirst().focus()).contains("global.json", "Directory.Packages.props");
        assertThat(parts.get(1).focus()).contains("проверку совместимости");
        assertThat(steps.get(0).asText()).isEqualTo(step);
        assertThat(DevelopmentPlan.create(steps,false)).hasSize(2).first()
                .extracting(DevelopmentPlan.Part::focus).isEqualTo(step);
    }

    @Test
    void preservesConstraintsAndBoundsWorkEvenForManySentences() {
        String action = "Подготовить сборку Godot 4.8 .NET с описанием всех зависимостей клиента. ";
        var steps = json.createArrayNode();
        for (int i=0;i<8;i++) steps.add(action.repeat(4));
        var parts = DevelopmentPlan.create(steps,true);
        assertThat(parts).hasSize(16);
        assertThat(parts.get(0).focus()+" "+parts.get(1).focus()).isEqualTo(action.repeat(4).strip());
        assertThatThrownBy(() -> DevelopmentPlan.create(steps.add("Лишний шаг"),true))
                .isInstanceOf(com.aiassistant.contracts.common.ContractException.class);
        String guarded = action + "Без изменения прав доступа, публикации сборки, автоматического слияния в основную ветку и удаления данных проекта.";
        assertThat(DevelopmentPlan.create(json.createArrayNode().add(guarded),true)).hasSize(1);
    }
}
