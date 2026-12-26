package com.aiassistant.agent;

import com.aiassistant.contracts.llm.ChatRequest.Purpose;

import java.util.Locale;
import java.util.regex.Pattern;

/** Classify the original instruction once. Never route on tool output, history, skills or memory. */
public final class TaskClassifier {
    private static final Pattern ARCHITECTURE = Pattern.compile(
            "архитектур|спроектир|проектирован|декомпозиц|architectur|system design|design (?:the |a )?system");
    private static final Pattern REVIEW = Pattern.compile(
            "ревью|аудит|проверь (?:безопасность|код)|code review|review (?:the |my )?(?:code|pr|pull request)|audit");
    private static final Pattern DIAGNOSIS = Pattern.compile(
            "гонк[аиу] (?:данных|потоков|при |в )|дедлок|взаимн[а-я]+ блокиров|утечк[аиу] памяти|первопричин|сложн[а-я]+ (?:баг|ошиб)"
            + "|race condition|deadlock|memory leak|root cause");
    private static final Pattern COMPLEX = Pattern.compile(
            "противореч|балансировк|сложн[а-я]+ (?:логик|механик|алгоритм)|боев[а-я]+ систем"
            + "|систем[а-я]* (?:боя|морали|ближнего боя)|поиск[а-я]* пути|пошагов[а-я]+ бо"
            + "|combat system|pathfind|complex (?:logic|algorithm|mechanic)|contradiction");
    private static final Pattern EXTRACTION = Pattern.compile(
            "классифиц|извлек|выдели|суммариз|перескаж|выжимк|транскри|classif|extract|summari");
    private static final Pattern ANALYSIS = Pattern.compile(
            "проанализируй|сравни|сопоставь|подробный анализ|analy[sz]e|compare");
    private static final Pattern WRITE_TESTS = Pattern.compile(
            "(?:напиши|добавь|write|add) (?:unit[- ]|юнит[- ])?(?:тест|test)");
    private static final Pattern DEVELOPMENT = Pattern.compile(
            "напиши|реализуй|исправ|тест|девлог|документац|gdscript|implement|test|fix|devlog|document");

    public static Purpose classify(String instruction) {
        String text = instruction.toLowerCase(Locale.ROOT).replace('ё', 'е').strip();
        if (ARCHITECTURE.matcher(text).find()) return Purpose.ARCHITECTURE;
        if (REVIEW.matcher(text).find()) return Purpose.REVIEW;
        if (DIAGNOSIS.matcher(text).find()) return Purpose.DIAGNOSIS;
        if (EXTRACTION.matcher(text).find()) return Purpose.EXTRACTION;
        if (WRITE_TESTS.matcher(text).find()) return Purpose.DEVELOPMENT;
        if (COMPLEX.matcher(text).find()) return Purpose.COMPLEX_LOGIC;
        if (ANALYSIS.matcher(text).find()) return Purpose.ANALYSIS;
        return DEVELOPMENT.matcher(text).find() ? Purpose.DEVELOPMENT : Purpose.GENERAL;
    }

    private TaskClassifier() {}
}
