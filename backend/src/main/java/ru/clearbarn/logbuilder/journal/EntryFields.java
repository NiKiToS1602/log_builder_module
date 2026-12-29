package ru.clearbarn.logbuilder.journal;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.access.JournalAccess;
import ru.clearbarn.logbuilder.directory.JournalDirectory;
import ru.clearbarn.logbuilder.journal.JournalApi.Column;
import ru.clearbarn.logbuilder.model.directory.DirectoryLocation;
import ru.clearbarn.logbuilder.model.directory.LocationId;
import ru.clearbarn.logbuilder.model.entry.CellId;
import ru.clearbarn.logbuilder.model.entry.EntryCell;
import ru.clearbarn.logbuilder.model.entry.JournalEntry;
import tools.jackson.databind.JsonNode;

import static ru.clearbarn.logbuilder.journal.EntryRequest.invalid;

@Component
class EntryFields {
    private final EntityManager entities;
    private final JournalDirectory directory;

    EntryFields(EntityManager entities, JournalDirectory directory) {
        this.entities = entities;
        this.directory = directory;
    }

    List<EntryCell> build(JournalAccess access, Long primaryLocationId, JournalEntry entry,
                          List<Column> columns, EntryApi.Create request, Set<String> imageIds) {
        var ids = columns.stream().map(c -> c.id().toString()).collect(Collectors.toSet());
        var skipped = request.skippedColumns() == null ? List.<String>of() : request.skippedColumns();
        if (!ids.containsAll(request.values().keySet()) || !ids.containsAll(skipped) || !ids.containsAll(imageIds)) {
            throw invalid("Неизвестный столбец журнала.");
        }
        var skips = new HashSet<>(skipped);
        if (skips.size() != skipped.size() || skips.stream().anyMatch(request.values()::containsKey)) {
            throw invalid("Передайте прочерк один раз и без значения.");
        }
        var date = request.clientDate() == null ? null : date(request.clientDate(), "clientDate");
        var cells = new ArrayList<EntryCell>();
        for (var field : columns) {
            var id = field.id().toString();
            var cell = new EntryCell();
            cell.setKey(new CellId(access.organizationId(), entry.getJournalId(), entry.getKey().id(), field.id()));
            cell.setFieldType(field.type());
            if (imageIds.contains(id)) {
                if (!"image".equals(field.type()) || skips.contains(id) || request.values().containsKey(id)) {
                    throw error(field, "Файл допустим только для поля изображения без значения и прочерка.");
                }
                cell.setState("filled");
            } else if (skips.contains(id)) {
                if ("sequence".equals(field.type())) throw error(field, "Номер нельзя пропустить.");
                cell.setState("skipped");
            } else {
                fill(cell, field, request.values().get(id), access, primaryLocationId, entry.getNumber(), date);
                if (field.required() && "empty".equals(cell.getState())) {
                    throw error(field, "Заполните обязательное поле или поставьте прочерк.");
                }
            }
            cells.add(cell);
        }
        return cells;
    }

    private void fill(EntryCell cell, Column field, JsonNode input, JournalAccess access,
                      Long primary, long number, LocalDate clientDate) {
        boolean empty = input == null || input.isNull();
        cell.setState("filled");
        if ("sequence".equals(field.type()) || !"manual".equals(field.fillMode())) {
            if (!empty) throw error(field, "Значение вычисляет сервер.");
            switch (field.fillMode()) {
                case "manual" -> cell.setNumberValue(BigDecimal.valueOf(number));
                case "author" -> cell.setMemberUid(access.memberUid());
                case "current_date" -> {
                    if (clientDate == null) throw error(field, "Укажите дату браузера в clientDate.");
                    cell.setDateValue(clientDate);
                }
                case "author_primary_location" -> {
                    if (primary == null || !activeLocation(access, primary)) cell.setState("empty");
                    else cell.setLocationId(primary);
                }
                default -> throw error(field, "Неизвестный режим заполнения.");
            }
        } else if ("confirmation".equals(field.type())) {
            if ("deferred".equals(field.confirmationTiming())) {
                if (!empty) throw error(field, "Подтверждение выполняется после сохранения.");
                cell.setState("pending");
            } else if (empty || !input.isBoolean() || !input.booleanValue()
                    || !canConfirm(access, field, access.memberUid())) {
                throw error(field, "Нужно подтверждение уполномоченного пользователя из текущей сессии.");
            }
        } else if (empty) {
            cell.setState("empty");
        } else {
            manual(cell, field, input, access);
        }
    }

    private void manual(EntryCell cell, Column field, JsonNode input, JournalAccess access) {
        switch (field.type()) {
            case "select" -> {
                if (!input.isString() || !field.options().contains(input.stringValue())) {
                    throw error(field, "Выберите один вариант из списка.");
                }
                cell.setTextValue(input.stringValue());
            }
            case "text", "comment" -> {
                if (!input.isString() || input.stringValue().indexOf(0) >= 0) throw error(field, "Ожидается текст.");
                var text = input.stringValue().strip();
                if (text.isEmpty()) cell.setState("empty");
                else cell.setTextValue(text);
            }
            case "number" -> {
                if (!input.isNumber()) throw error(field, "Ожидается конечное число.");
                var value = input.decimalValue();
                if (value.scale() > 16383 || (long) value.precision() - value.scale() > 131072) {
                    throw error(field, "Число не помещается в numeric.");
                }
                cell.setNumberValue(value);
            }
            case "boolean", "checkbox" -> {
                if (!input.isBoolean()) throw error(field, "Ожидается true или false.");
                cell.setBooleanValue(input.booleanValue());
            }
            case "date", "next_entry_date" -> {
                if (!input.isString()) throw error(field, "Ожидается строка с датой.");
                cell.setDateValue(date(input.stringValue(), "values." + field.id()));
            }
            case "employee" -> {
                UUID member;
                try {
                    if (!input.isString() || input.stringValue().length() != 36) throw new IllegalArgumentException();
                    member = UUID.fromString(input.stringValue());
                } catch (IllegalArgumentException ex) {
                    throw error(field, "Укажите UUID сотрудника.");
                }
                if (!directory.eligible(access, null, member)) throw error(field, "Сотрудник недоступен.");
                cell.setMemberUid(member);
            }
            case "location" -> {
                if (!input.isIntegralNumber() || !input.canConvertToLong() || !activeLocation(access, input.longValue())) {
                    throw error(field, "Филиал недоступен.");
                }
                cell.setLocationId(input.longValue());
            }
            case "image" -> throw error(field, "Загрузка изображений через JSON недоступна.");
            default -> throw error(field, "Неизвестный тип столбца.");
        }
    }

    private boolean activeLocation(JournalAccess access, long id) {
        if (!access.allowedLocationIds().contains(id)) return false;
        var location = entities.find(DirectoryLocation.class, new LocationId(access.organizationId(), id));
        return location != null && !location.getIsRemoved() && "active".equals(location.getStatus());
    }

    static boolean canConfirm(JournalAccess access, Column field, UUID author) {
        return switch (field.confirmationRule()) {
            case "anyone" -> true;
            case "author" -> access.memberUid().equals(author);
            case "anyone_except_author" -> !access.memberUid().equals(author);
            case "manager" -> access.role() == JournalAccess.Role.MANAGER;
            case "owner" -> access.role() == JournalAccess.Role.OWNER;
            case "manager_or_owner" -> access.role() == JournalAccess.Role.MANAGER
                || access.role() == JournalAccess.Role.OWNER;
            case "selected_members" -> field.approverUids().contains(access.memberUid());
            default -> false;
        };
    }

    private static LocalDate date(String text, String path) {
        if (text != null && text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && !text.startsWith("0000")) {
            try {
                return LocalDate.parse(text);
            } catch (DateTimeParseException ignored) {
                // Report impossible dates and malformed dates consistently.
            }
        }
        throw invalid(path + " — укажите существующую дату YYYY-MM-DD.");
    }

    private static ResponseStatusException error(Column field, String message) {
        return invalid("values." + field.id() + " — " + message);
    }
}
