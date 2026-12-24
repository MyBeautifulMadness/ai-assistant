package com.aiassistant.agent;

import com.aiassistant.contracts.llm.ChatRequest.Purpose;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class TaskClassifierTest {
    @ParameterizedTest
    @CsvSource({
            "Спроектируй архитектуру боевой системы, ARCHITECTURE",
            "Проведи код-ревью этого PR, REVIEW",
            "Найди причину утечки памяти, DIAGNOSIS",
            "Реализуй систему морали отряда, COMPLEX_LOGIC",
            "Напиши тесты системы морали, DEVELOPMENT",
            "Сравни две версии плана, ANALYSIS",
            "Извлеки даты из транскрипции, EXTRACTION",
            "Write tests for combat system, DEVELOPMENT",
            "Hello, GENERAL"
    })
    void classifiesOriginalInstructions(String text, Purpose expected) {
        assertThat(TaskClassifier.classify(text)).isEqualTo(expected);
    }
}
