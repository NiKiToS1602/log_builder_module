package ru.clearbarn.logbuilder.journal;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

record HistoryLayout(String title, List<JournalApi.Column> columns, ZoneId zone) {
    List<String> headers() {
        var labels = new ArrayList<>(List.of("Запись", "Время события (" + zone + ")", "Событие", "Участник", "Роль"));
        for (var column : columns) labels.add(column.name());
        labels.add("Предупреждения");
        return labels;
    }

    List<String> values(HistoryApi.Event event) {
        var entry = event.entry();
        String action = switch (event.eventType()) {
            case "entry_created" -> "Добавлена запись";
            case "entry_corrected" -> "Исправление " + event.after().get("version") + " • " + event.after().get("reason");
            default -> "Подтверждение • " + name(event.columnId());
        };
        var values = new ArrayList<>(List.of(Long.toString(entry.number()), event.occurredAt().atZone(zone).toOffsetDateTime().toString(),
            action, event.actorName(), role(event.actorRole())));
        for (var column : columns) {
            var id = column.id();
            values.add(switch (entry.states().get(id)) {
                case "skipped" -> "—";
                case "pending" -> "Ожидает подтверждения";
                case "empty" -> "";
                default -> display(entry.values().get(id));
            });
        }
        values.add(entry.warnings().stream().map(w -> name(w.columnId()) + " вне диапазона")
            .collect(Collectors.joining(", ")));
        return values;
    }

    private String name(UUID id) {
        return columns.stream().filter(c -> c.id().equals(id)).map(JournalApi.Column::name)
            .findFirst().orElse("Подпись");
    }

    private String display(Object value) {
        return switch (value) {
            case EntryApi.Attachment file -> file.originalName() + " (" + file.mediaType() + ", " + file.sizeBytes() + " Б)";
            case EntryApi.Confirmation sign -> sign.fullName() + " (" + role(sign.role()) + "), " + sign.confirmedAt().atZone(zone).toOffsetDateTime();
            case Boolean flag -> flag ? "Да" : "Нет";
            case BigDecimal number -> number.toPlainString();
            default -> value.toString();
        };
    }

    private static String role(String role) {
        return switch (role) {
            case "owner" -> "Владелец";
            case "manager" -> "Менеджер";
            case "employee" -> "Сотрудник";
            default -> role;
        };
    }
}
