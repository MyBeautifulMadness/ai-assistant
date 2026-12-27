package com.aiassistant.interfaces;

import com.aiassistant.contracts.common.Page;
import com.aiassistant.contracts.memory.MemoryService.Fact;

/** Command syntax and presentation shared by Telegram and the interactive CLI. */
public record MemoryCommand(long number, boolean confirmed) {
    public static final int PAGE_SIZE = 10;

    public static int offset(String arg) {
        try {
            int page = arg.isBlank() ? 1 : Integer.parseInt(arg);
            if (page < 1) throw new NumberFormatException();
            return Math.multiplyExact(page - 1, PAGE_SIZE);
        } catch (NumberFormatException | ArithmeticException e) {
            throw new IllegalArgumentException("Укажите номер страницы, например /memory 2.");
        }
    }

    public static MemoryCommand parseForget(String arg) {
        String[] parts = arg.strip().split("\\s+", 2);
        try {
            long number = Long.parseLong(parts[0]);
            if (number < 1 || (parts.length == 2 && !parts[1].equalsIgnoreCase("да"))) {
                throw new NumberFormatException();
            }
            return new MemoryCommand(number, parts.length == 2);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Укажите номер факта из /memory, например /forget 3.");
        }
    }

    public static String list(Page<Fact> page) {
        if (page.getItems().isEmpty()) return page.getOffset() == 0
            ? "В общей памяти пока нет фактов." : "На этой странице нет фактов. Вернуться → /memory";
        var result = new StringBuilder("Общая память");
        for (var fact : page.getItems()) {
            result.append("\n№").append(fact.number()).append(" · ").append(display(fact));
        }
        if (page.isHasMore()) result.append("\nДальше → /memory ").append(page.getOffset() / PAGE_SIZE + 2);
        return result.append("\nУдалить факт → /forget ").append(page.getItems().getFirst().number()).toString();
    }

    public static String confirmation(Fact fact) {
        return "Удалить из общей памяти факт №" + fact.number() + " «" + display(fact)
            + "»?\nИстория диалогов сохранится.\nДля подтверждения введите /forget " + fact.number() + " да";
    }

    public static String deleted(long number) {
        return "Факт №" + number + " удалён из общей памяти.";
    }

    private static String display(Fact fact) {
        String value = fact.project().isEmpty() ? fact.text() : "#" + fact.project() + " · " + fact.text();
        return value.replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}]+", " ");
    }
}
