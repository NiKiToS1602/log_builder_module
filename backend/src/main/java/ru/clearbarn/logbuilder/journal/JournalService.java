package ru.clearbarn.logbuilder.journal;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.access.JournalAccess;
import ru.clearbarn.logbuilder.audit.AuditTrail;
import ru.clearbarn.logbuilder.directory.JournalDirectory;
import ru.clearbarn.logbuilder.model.directory.DirectoryLocation;
import ru.clearbarn.logbuilder.model.directory.LocationId;
import ru.clearbarn.logbuilder.model.journal.Journal;
import ru.clearbarn.logbuilder.model.journal.JournalSchedule;
import ru.clearbarn.logbuilder.model.journal.JournalScheduleId;
import ru.clearbarn.logbuilder.model.shared.OrganizationObjectId;
import ru.clearbarn.logbuilder.model.template.JournalTemplate;
import ru.clearbarn.logbuilder.template.SystemTemplates;

@Service
class JournalService {
    private final JournalStore store;
    private final EntityManager entities;
    private final AuditTrail audit;
    private final JournalDirectory directory;

    private final SystemTemplates library;

    JournalService(JournalStore store, EntityManager entities, JournalDirectory directory, AuditTrail audit,
                   SystemTemplates library) {
        this.library = library;
        this.directory = directory;
        this.store = store;
        this.entities = entities;
        this.audit = audit;
    }

    @Transactional
    JournalApi.Detail create(JournalAccess access, JournalApi.Create request) {
        requireEditor(access);
        String name = validatedName(request.name());
        boolean draft = "draft".equals(request.status());
        if (!draft && request.status() != null && !"active".equals(request.status())) {
            throw invalid("При создании доступны только draft и active.");
        }
        validateAssignment(access, request.locationId(), request.responsibleUid(), draft, false);
        checkTemplate(access, request.templateId(), request.systemTemplateId(), request.templateVersion());
        var action = audit.begin(access);
        var settings = JournalScheduleSettings.from(null).with(request.startDate(), request.schedule(), draft);

        var journal = new Journal();
        journal.setKey(new OrganizationObjectId(access.organizationId(), UUID.randomUUID()));
        journal.setName(name);
        journal.setTemplateId(request.templateId());
        journal.setSystemTemplateId(request.systemTemplateId());
        journal.setTemplateVersion(request.templateVersion());
        journal.setLocationId(request.locationId());
        journal.setResponsibleUid(request.responsibleUid());
        journal.setCreatedByUid(access.memberUid());
        journal.setStatus(draft ? "draft" : "active");
        if (!draft) requireAvailableName(journal, name);

        entities.persist(journal);
        entities.flush(); // The database copies the template fields on insert.
        saveSchedule(journal, null, settings);
        recordChange(action, journal, draft ? "draft_created" : "journal_created", null, settings);
        return detail(journal, settings);
    }

    @Transactional(readOnly = true)
    JournalApi.Page list(JournalAccess access, int page, int size, boolean includeArchived, String status) {
        requireAccess(access);
        if (page < 0 || size < 1 || size > 100 || (long) page * size > Integer.MAX_VALUE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Некорректные параметры пагинации.");
        }
        if (status != null && !List.of("active", "draft", "completed", "archived").contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Неизвестный статус журнала.");
        }
        if (access.allowedLocationIds().isEmpty()) {
            return new JournalApi.Page(List.of(), page, size, false);
        }
        var journals = store.list(access, page * size, size + 1, includeArchived || status != null,
            status == null ? "all" : status);
        var items = journals.stream().limit(size).map(JournalApi.Summary::from).toList();
        return new JournalApi.Page(items, page, size, journals.size() > size);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    JournalApi.Detail get(JournalAccess access, UUID id) {
        var journal = store.find(access, id, LockModeType.NONE);
        return detail(journal, JournalScheduleSettings.from(findSchedule(journal)));
    }

    @Transactional
    JournalApi.Detail update(JournalAccess access, UUID id, JournalApi.Update request) {
        requireEditor(access);
        var journal = store.find(access, id, LockModeType.PESSIMISTIC_WRITE);
        requireVersion(request.version());
        checkVersion(journal, request.version());
        boolean draft = "draft".equals(journal.getStatus());
        if (!draft && !"active".equals(journal.getStatus())) {
            throw conflict("Редактировать можно только активный журнал или черновик.");
        }
        if (!draft && request.locationId() != null && !request.locationId().equals(journal.getLocationId())) {
            throw conflict("Филиал активного журнала изменить нельзя.");
        }
        Long location = draft ? request.locationId() : journal.getLocationId();
        validateAssignment(access, location, request.responsibleUid(), draft, false);
        String name = validatedName(request.name());
        boolean nameChanged = !journal.getName().equals(name);
        if (!draft && nameChanged) requireAvailableName(journal, name);
        var stored = findSchedule(journal);
        var previous = JournalScheduleSettings.from(stored);
        var settings = draft
            ? JournalScheduleSettings.from(null).with(request.startDate(), request.schedule(), true)
            : previous.with(request.startDate(), request.schedule(), false);
        boolean settingsChanged = !previous.equals(settings);
        if (nameChanged || !Objects.equals(journal.getResponsibleUid(), request.responsibleUid())
                || !Objects.equals(journal.getLocationId(), location) || settingsChanged) {
            var action = audit.begin(access);
            var before = auditData(journal, previous);
            journal.setName(name);
            journal.setLocationId(location);
            journal.setResponsibleUid(request.responsibleUid());
            if (settingsChanged) {
                saveSchedule(journal, stored, settings);
                journal.setUpdatedAt(Instant.now());
            }
            entities.flush();
            recordChange(action, journal, draft ? "draft_updated" : "journal_updated", before, settings);
        }
        return detail(journal, settings);
    }

    @Transactional
    JournalApi.Detail activate(JournalAccess access, UUID id, Long version) {
        var journal = lockForTransition(access, id, version, "draft");
        var settings = JournalScheduleSettings.from(findSchedule(journal));
        if (settings.startDate() == null) throw invalid("Укажите дату начала журнала.");
        validateAssignment(access, journal.getLocationId(), journal.getResponsibleUid(), false, true);
        checkTemplate(access, journal.getTemplateId(), journal.getSystemTemplateId(), journal.getTemplateVersion());
        var columns = store.columns(journal);
        if (columns.isEmpty()) throw conflict("В журнале нет столбцов.");
        requireAvailableName(journal, journal.getName());
        transition(access, journal, settings, "active");
        return new JournalApi.Detail(JournalApi.Summary.from(journal), columns, settings.startDate(), settings.schedule());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    JournalApi.Detail complete(JournalAccess access, UUID id, Long version) {
        var journal = lockForTransition(access, id, version, "active");
        var settings = JournalScheduleSettings.from(findSchedule(journal));
        transition(access, journal, settings, "completed");
        return detail(journal, settings);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    JournalApi.Detail reopen(JournalAccess access, UUID id, Long version, String expected) {
        var journal = lockForTransition(access, id, version, expected);
        if (store.activeNameTaken(journal)) throw conflict("В филиале уже есть активный журнал с таким названием.");
        var settings = JournalScheduleSettings.from(findSchedule(journal));
        var action = audit.begin(access);
        var before = auditData(journal, settings);
        journal.setStatus("active");
        journal.setCompletedAt(null);
        journal.setArchivedAt(null);
        entities.flush();
        recordChange(action, journal, "completed".equals(expected) ? "journal_resumed" : "journal_restored",
            before, settings);
        return detail(journal, settings);
    }

    private Journal lockForTransition(JournalAccess access, UUID id, Long version, String expected) {
        requireEditor(access);
        var journal = store.find(access, id, LockModeType.PESSIMISTIC_WRITE);
        requireVersion(version);
        checkVersion(journal, version);
        if (!expected.equals(journal.getStatus())) throw conflict("Недопустимый переход статуса журнала.");
        return journal;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    void delete(JournalAccess access, UUID id, long version) {
        requireEditor(access);
        var journal = store.find(access, id, LockModeType.PESSIMISTIC_WRITE);
        requireVersion(version);
        if ("archived".equals(journal.getStatus())) return;
        checkVersion(journal, version);
        var settings = JournalScheduleSettings.from(findSchedule(journal));
        if ("draft".equals(journal.getStatus())) {
            if (journal.getLocationId() != null || journal.getResponsibleUid() != null || store.hasEntries(journal)) {
                throw conflict("Удалить можно только черновик без записей и назначений.");
            }
            var action = audit.begin(access);
            var before = auditData(journal, settings);
            journal.setDeletedAt(Instant.now());
            entities.flush();
            recordChange(action, journal, "draft_deleted", before, settings);
            return;
        }
        transition(access, journal, settings, "archived");
    }

    private void transition(JournalAccess access, Journal journal, JournalScheduleSettings settings, String target) {
        if ("active".equals(journal.getStatus()) && store.hasUnresolvedConfirmations(journal)) {
            throw conflict("completed".equals(target) ? "Подтвердите все записи перед завершением журнала."
                : "Подтвердите все записи перед архивацией журнала.");
        }
        var action = audit.begin(access);
        var before = auditData(journal, settings);
        journal.setStatus(target);
        String event = switch (target) {
            case "active" -> "journal_activated";
            case "completed" -> {
                journal.setCompletedAt(Instant.now());
                yield "journal_completed";
            }
            case "archived" -> {
                journal.setArchivedAt(Instant.now());
                yield "journal_archived";
            }
            default -> throw new IllegalArgumentException(target);
        };
        entities.flush();
        recordChange(action, journal, event, before, settings);
    }

    private JournalApi.Detail detail(Journal journal, JournalScheduleSettings settings) {
        return new JournalApi.Detail(
            JournalApi.Summary.from(journal), store.columns(journal), settings.startDate(), settings.schedule()
        );
    }

    private JournalSchedule findSchedule(Journal journal) {
        var key = journal.getKey();
        return entities.find(JournalSchedule.class, new JournalScheduleId(key.organizationId(), key.id()));
    }

    private void saveSchedule(Journal journal, JournalSchedule stored, JournalScheduleSettings settings) {
        if (settings.schedule() == null) {
            if (stored != null) entities.remove(stored);
            return;
        }
        if (stored != null) {
            settings.applyTo(stored);
            return;
        }
        var schedule = new JournalSchedule();
        var key = journal.getKey();
        schedule.setKey(new JournalScheduleId(key.organizationId(), key.id()));
        settings.applyTo(schedule);
        entities.persist(schedule);
    }

    private void validateAssignment(JournalAccess access, Long locationId, UUID uid, boolean draft, boolean activating) {
        if (access.allowedLocationIds().isEmpty()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Нет доступных филиалов.");
        if (locationId == null) {
            if (!draft) throw invalid("Укажите филиал.");
        } else {
            if (locationId <= 0) throw invalid("Укажите корректный филиал.");
            if (!access.allowedLocationIds().contains(locationId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Филиал недоступен.");
            }
            var location = entities.find(DirectoryLocation.class, new LocationId(access.organizationId(), locationId));
            if (location == null || Boolean.TRUE.equals(location.getIsRemoved()) || !"active".equals(location.getStatus())) {
                throw invalid("Филиал должен быть действующим.");
            }
            if (activating && (location.getSourcePayload() == null
                    || !(location.getSourcePayload().get("legal_entity") instanceof Map<?, ?> legal)
                    || !(legal.get("name") instanceof String name) || name.isBlank())) {
                throw invalid("Для филиала не указано юридическое лицо.");
            }
        }
        if (activating && uid == null) throw invalid("Выберите ответственного.");
        if (uid != null && !directory.eligible(access, locationId, uid)) {
            throw invalid("Ответственный должен быть действующим сотрудником доступного филиала.");
        }
    }

    private void requireAvailableName(Journal journal, String name) {
        if (store.nameTaken(journal, name)) throw conflict("Журнал с таким названием уже есть.");
    }

    private void checkTemplate(JournalAccess access, UUID id, UUID systemId, Long version) {
        requireVersion(version);
        if ((id == null) == (systemId == null)) throw invalid("Выберите ровно один шаблон.");
        if (systemId != null) {
            library.requireVersion(systemId, version);
            return;
        }
        var template = entities.find(JournalTemplate.class,
            new OrganizationObjectId(access.organizationId(), id), LockModeType.PESSIMISTIC_READ);
        if (template == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Шаблон недоступен.");
        if (!"active".equals(template.getStatus()) || !template.getVersion().equals(version)) {
            throw conflict("Шаблон архивирован или его версия изменилась.");
        }
    }

    private void recordChange(AuditTrail.Action action, Journal journal, String type,
                              Map<String, Object> before, JournalScheduleSettings settings) {
        audit.journal(action, journal, null, type, before, auditData(journal, settings));
    }

    private static Map<String, Object> auditData(Journal journal, JournalScheduleSettings settings) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("name", journal.getName());
        if (journal.getSystemTemplateId() != null) {
            data.put("systemTemplateId", journal.getSystemTemplateId());
            data.put("templateVersion", journal.getTemplateVersion());
        }
        data.put("status", journal.getStatus());
        data.put("version", journal.getVersion());
        data.put("responsibleUid", Objects.toString(journal.getResponsibleUid(), null));
        data.put("locationId", journal.getLocationId());
        data.put("completedAt", Objects.toString(journal.getCompletedAt(), null));
        data.put("deletedAt", Objects.toString(journal.getDeletedAt(), null));
        data.put("archivedAt", Objects.toString(journal.getArchivedAt(), null));
        data.put("startDate", Objects.toString(settings.startDate(), null));
        data.put("schedule", settings.auditSchedule());
        return data;
    }

    private static void requireAccess(JournalAccess access) {
        if (access == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Требуется вход.");
        }
    }

    private static void requireEditor(JournalAccess access) {
        requireAccess(access);
        if (access.role() == JournalAccess.Role.EMPLOYEE) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Нет права изменять журналы.");
        }
    }

    private static String validatedName(String name) {
        if (name == null || name.isBlank() || name.indexOf(0) >= 0) {
            throw invalid("Укажите название журнала.");
        }
        return name.strip();
    }

    private static void requireVersion(Long version) {
        if (version == null || version < 0) {
            throw invalid("Укажите неотрицательную версию.");
        }
    }

    private static void checkVersion(Journal journal, long version) {
        if (journal.getVersion() != version) {
            throw conflict("Версия журнала изменилась.");
        }
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, message);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
