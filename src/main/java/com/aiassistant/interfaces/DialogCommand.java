package com.aiassistant.interfaces;

/** Shared syntax for the interactive CLI and Telegram. */
public record DialogCommand(long number, String title, boolean confirmed) {
    public static DialogCommand parse(String command, String arg) {
        String[] parts = arg.strip().split("\\s+", 2);
        String rest = parts.length == 2 ? parts[1] : "";
        long number;
        try {
            number = Long.parseLong(parts[0]);
            if (number <= 0) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Укажите номер диалога из /conversations.");
        }
        return switch (command) {
            case "/use", "/context" -> {
                if (!rest.isEmpty()) throw new IllegalArgumentException("Пример: " + command + " 2");
                yield new DialogCommand(number, "", false);
            }
            case "/rename" -> {
                if (rest.isBlank()) throw new IllegalArgumentException("Пример: /rename 2 Подготовка к защите");
                yield new DialogCommand(number, rest, false);
            }
            case "/delete" -> new DialogCommand(number, "", rest.equalsIgnoreCase("да"));
            default -> throw new IllegalArgumentException("Неизвестная команда.");
        };
    }

    public static long contextNumber(String arg, Long selected) {
        if (!arg.isBlank()) return parse("/context", arg).number();
        if (selected == null) throw new IllegalArgumentException(
            "Выберите диалог через /use или укажите его номер в команде /context 2.");
        return selected;
    }

    public String confirmation(String name) {
        return "Удалить диалог №" + number + " «" + name + "»?\n"
            + "Переписка и результаты задач будут удалены. Общая память и напоминания сохранятся.\n"
            + "Для подтверждения введите /delete " + number + " да";
    }
}
