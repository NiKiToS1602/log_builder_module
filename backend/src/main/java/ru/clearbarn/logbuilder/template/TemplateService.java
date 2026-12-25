package ru.clearbarn.logbuilder.template;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.access.JournalAccess;
import ru.clearbarn.logbuilder.audit.AuditTrail;
import ru.clearbarn.logbuilder.model.shared.OrganizationObjectId;
import ru.clearbarn.logbuilder.model.template.JournalTemplate;

import static ru.clearbarn.logbuilder.template.TemplateApi.*;
import static ru.clearbarn.logbuilder.template.TemplateValidation.*;

@Service
class TemplateService {
    private final TemplateStore store;
    private final EntityManager entities;
    private final AuditTrail audit;

    TemplateService(TemplateStore store, EntityManager entities, AuditTrail audit) {
        this.store = store;
        this.entities = entities;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    TemplatePage list(JournalAccess access, int page, int size, boolean includeArchived) {
        requireAccess(access);
        if (page < 0 || size < 1 || size > 100 || (long) page * size > Integer.MAX_VALUE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Некорректные параметры пагинации.");
        }
        var templates = store.list(access.organizationId(), page * size, size + 1, includeArchived);
        var items = templates.stream().limit(size).map(TemplateSummary::from).toList();
        return new TemplatePage(items, page, size, templates.size() > size);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    TemplateDetail get(JournalAccess access, UUID id) {
        requireAccess(access);
        var template = find(access, id, LockModeType.NONE);
        return new TemplateDetail(TemplateSummary.from(template), store.columns(template.getKey()));
    }

    @Transactional
    TemplateDetail create(JournalAccess access, CreateTemplate request) {
        requireEditor(access);
        var template = new JournalTemplate();
        template.setKey(new OrganizationObjectId(access.organizationId(), UUID.randomUUID()));
        template.setCreatedByUid(access.memberUid());
        template.setStatus("active");
        template.setName(validateName(request.name()));
        template.setDescription(validateText(request.description()));
        var columns = validateColumns(request.columns(), List.of());
        validateApprovers(access, columns);
        var action = audit.begin(access);
        entities.persist(template);
        store.saveColumns(template.getKey(), List.of(), columns);
        return save(template, columns, action, "template_created", null);
    }

    @Transactional
    TemplateDetail update(JournalAccess access, UUID id, UpdateTemplate request) {
        requireEditor(access);
        var template = find(access, id, LockModeType.PESSIMISTIC_WRITE);
        checkVersion(template, request.version());
        if (!"active".equals(template.getStatus())) {
            throw conflict("Редактировать можно только активный шаблон.");
        }
        var name = validateName(request.name());
        var description = validateText(request.description());
        var previous = store.columns(template.getKey());
        var columns = validateColumns(request.columns(), previous);
        validateApprovers(access, columns);
        if (template.getName().equals(name) && Objects.equals(template.getDescription(), description)
                && previous.equals(columns)) {
            return new TemplateDetail(TemplateSummary.from(template), previous);
        }

        var action = audit.begin(access);
        var before = auditData(template, previous);
        template.setName(name);
        template.setDescription(description);
        // A change to columns alone must advance the version checked by journal creation.
        template.setUpdatedAt(Instant.now());
        store.saveColumns(template.getKey(), previous, columns);
        return save(template, columns, action, "template_updated", before);
    }

    @Transactional
    void archive(JournalAccess access, UUID id, long version) {
        requireEditor(access);
        var template = find(access, id, LockModeType.PESSIMISTIC_WRITE);
        if ("archived".equals(template.getStatus()) && version >= 0) {
            return;
        }
        checkVersion(template, version);
        var columns = store.columns(template.getKey());
        var action = audit.begin(access);
        var before = auditData(template, columns);
        template.setStatus("archived");
        save(template, columns, action, "template_archived", before);
    }

    private JournalTemplate find(JournalAccess access, UUID id, LockModeType lock) {
        var key = new OrganizationObjectId(access.organizationId(), id);
        var template = entities.find(JournalTemplate.class, key, lock);
        if (template == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Шаблон недоступен.");
        }
        return template;
    }

    private void validateApprovers(JournalAccess access, List<TemplateColumn> columns) {
        var uids = columns.stream().flatMap(c -> c.approverUids().stream()).collect(Collectors.toSet());
        if (!store.activeMembers(access.organizationId(), uids)) {
            throw invalid("Подписанты должны быть действующими сотрудниками организации.");
        }
    }

    private TemplateDetail save(JournalTemplate template, List<TemplateColumn> columns, AuditTrail.Action action,
                                String type, Map<String, Object> before) {
        entities.flush();
        audit.template(action, template, type, before, auditData(template, columns));
        return new TemplateDetail(TemplateSummary.from(template), columns);
    }

    private static Map<String, Object> auditData(JournalTemplate template, List<TemplateColumn> columns) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("name", template.getName());
        data.put("description", template.getDescription());
        data.put("status", template.getStatus());
        data.put("version", template.getVersion());
        data.put("columns", columns);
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
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Нет права изменять шаблоны.");
        }
    }

    private static void checkVersion(JournalTemplate template, Long version) {
        if (version == null || version < 0) {
            throw invalid("Укажите неотрицательную версию.");
        }
        if (!template.getVersion().equals(version)) {
            throw conflict("Версия шаблона изменилась.");
        }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
