package ru.clearbarn.logbuilder.template;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.template.TemplateApi.TemplateColumn;

final class TemplateValidation {
    private static final Set<String> TYPES = Set.of(
        "sequence", "text", "number", "date", "next_entry_date", "employee", "location", "image", "confirmation", "boolean",
        "comment", "select", "checkbox"
    );
    private static final Map<String, String> AUTO_MODES = Map.of(
        "date", "current_date", "employee", "author", "location", "author_primary_location"
    );
    private static final Set<String> RULES = Set.of(
        "anyone", "author", "anyone_except_author", "manager", "owner", "manager_or_owner", "selected_members"
    );

    private TemplateValidation() {
    }

    static String validateName(String value) {
        if (value == null || value.isBlank()) {
            throw invalid("Укажите название шаблона и каждого столбца.");
        }
        return validateText(value).strip();
    }

    static String validateText(String value) {
        if (value != null && value.indexOf(0) >= 0) {
            throw invalid("Текст содержит недопустимый символ.");
        }
        return value;
    }

    static List<TemplateColumn> validateColumns(List<TemplateColumn> input, List<TemplateColumn> previous) {
        if (input == null || input.isEmpty()) {
            throw invalid("Добавьте хотя бы один столбец.");
        }
        var result = new ArrayList<TemplateColumn>();
        var existing = new HashMap<UUID, String>();
        previous.forEach(column -> existing.put(column.id(), column.type()));
        for (var column : input) {
            int position = result.size();
            if (column == null || column.type() == null || !TYPES.contains(column.type())) {
                throw invalid("Неизвестный тип столбца.");
            }
            String oldType = existing.remove(column.id());
            if (column.id() != null && oldType == null) {
                throw invalid("Идентификатор столбца не принадлежит шаблону или повторяется.");
            }
            if ("boolean".equals(column.type()) && !"boolean".equals(oldType)) {
                throw invalid("Тип «Да / нет» доступен только для существующих полей этого типа.");
            }
            if (column.position() != null && column.position() != position) {
                throw invalid("Позиция столбца должна совпадать с его индексом в массиве, начиная с нуля.");
            }
            if (column.required() == null) {
                throw invalid("Укажите обязательность каждого столбца.");
            }
            var type = column.type();
            String title = type.equals("sequence") ? "№" : validateName(column.name());
            String mode = column.fillMode() == null ? "manual" : column.fillMode();
            if (!mode.equals("manual") && !mode.equals(AUTO_MODES.get(type))) {
                throw invalid("Недопустимый режим заполнения столбца «" + title + "».");
            }
            if (column.placeholder() != null && !type.equals("text") && !type.equals("number")) {
                throw invalid("Подсказка доступна только для текста и числа.");
            }
            validateRange(column);
            var approvers = validateConfirmation(column);
            result.add(new TemplateColumn(
                column.id() == null ? UUID.randomUUID() : column.id(), position, title, type, column.required(),
                validateText(column.placeholder()), mode, column.minValue(), column.maxValue(),
                column.confirmationRule(), column.confirmationTiming(), approvers,
                validateText(column.description()), options(column)
            ));
        }
        return List.copyOf(result);
    }

    private static List<String> options(TemplateColumn column) {
        if (!"select".equals(column.type())) {
            if (column.options() != null) throw invalid("Варианты доступны только для списка.");
            return null;
        }
        if (column.options() == null || column.options().isEmpty()) throw invalid("Добавьте варианты выбора.");
        var choices = new java.util.LinkedHashSet<String>();
        for (String item : column.options()) {
            if (item == null || item.isBlank() || !choices.add(validateText(item).strip())) {
                throw invalid("Варианты должны быть непустыми и уникальными.");
            }
        }
        return List.copyOf(choices);
    }

    private static void validateRange(TemplateColumn column) {
        var min = column.minValue();
        var max = column.maxValue();
        if ((min != null || max != null) && !"number".equals(column.type())) {
            throw invalid("Границы допустимы только для числа.");
        }
        if (!fitsNumeric(min) || !fitsNumeric(max)) {
            throw invalid("Граница выходит за допустимый числовой диапазон.");
        }
        if (min != null && max != null && min.compareTo(max) > 0) {
            throw invalid("Минимум не может быть больше максимума.");
        }
    }

    private static boolean fitsNumeric(BigDecimal value) {
        // PostgreSQL numeric without a declared precision or scale.
        return value == null || (value.scale() <= 16383 && (long) value.precision() - value.scale() <= 131072);
    }

    private static List<UUID> validateConfirmation(TemplateColumn column) {
        var rule = column.confirmationRule();
        var timing = column.confirmationTiming();
        if ("confirmation".equals(column.type())) {
            if (rule == null || !RULES.contains(rule) || !("on_entry".equals(timing) || "deferred".equals(timing))) {
                throw invalid("Укажите допустимое правило и время подтверждения.");
            }
        } else if (rule != null || timing != null) {
            throw invalid("Правило и время применимы только к подтверждению.");
        }
        List<UUID> uids = column.approverUids() == null ? List.of() : column.approverUids();
        if (!"selected_members".equals(rule)) {
            if (!uids.isEmpty()) {
                throw invalid("Список подписантов допустим только для правила selected_members.");
            }
            return List.of();
        }
        if (uids.isEmpty()) {
            throw invalid("Выберите хотя бы одного подписанта.");
        }
        if (uids.stream().anyMatch(Objects::isNull) || new HashSet<>(uids).size() != uids.size()) {
            throw invalid("Подписанты не должны повторяться или быть пустыми.");
        }
        return uids.stream().sorted(Comparator.comparing(UUID::toString)).toList();
    }

    static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, message);
    }
}
