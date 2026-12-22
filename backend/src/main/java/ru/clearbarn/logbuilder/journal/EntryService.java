package ru.clearbarn.logbuilder.journal;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.access.JournalAccess;
import ru.clearbarn.logbuilder.model.audit.AuditEvent;
import ru.clearbarn.logbuilder.model.directory.DirectoryMember;
import ru.clearbarn.logbuilder.model.directory.MemberId;
import ru.clearbarn.logbuilder.model.entry.CellConfirmation;
import ru.clearbarn.logbuilder.model.entry.EntryCell;
import ru.clearbarn.logbuilder.model.entry.JournalEntry;
import ru.clearbarn.logbuilder.model.journal.Journal;
import ru.clearbarn.logbuilder.model.shared.OrganizationObjectId;

@Service
class EntryService {
    private final JournalStore journals;
    private final EntryStore entries;
    private final EntryFields fields;
    private final EntityManager entities;

    EntryService(JournalStore journals, EntryStore entries, EntryFields fields, EntityManager entities) {
        this.journals = journals;
        this.entries = entries;
        this.fields = fields;
        this.entities = entities;
    }

    @Transactional
    EntryApi.Detail create(JournalAccess access, UUID journalId, String key, EntryApi.Create request) {
        if (!key.matches("[!-~]{1,128}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Некорректный Idempotency-Key.");
        }
        // Serialize with other writers and journal closure before checking the request key.
        var journal = journals.find(access, journalId, LockModeType.PESSIMISTIC_WRITE);
        String hash = EntryRequest.hash(request);
        var previous = entries.previous(journal, access.memberUid(), key);
        if (previous != null) {
            if (!hash.equals(previous.getRequestHash())) throw conflict("Этот ключ использован для другого запроса.");
            return detail(journal, previous);
        }
        if (!"active".equals(journal.getStatus())) throw conflict("Запись доступна только в активном журнале.");
        if (!journal.getTemplateVersion().equals(request.schemaVersion())) throw conflict("Версия схемы не совпадает.");

        var actor = entities.find(DirectoryMember.class, new MemberId(access.organizationId(), access.memberUid()));
        if (actor == null || actor.getIsRemoved() || !"active".equals(actor.getStatus())
                || actor.getFullName() == null || actor.getFullName().isBlank()) {
            throw conflict("Профиль автора недоступен в каталоге.");
        }
        var entry = new JournalEntry();
        entry.setKey(new OrganizationObjectId(access.organizationId(), UUID.randomUUID()));
        entry.setJournalId(journalId);
        entry.setAuthorUid(access.memberUid());
        entry.setIdempotencyKey(key);
        entry.setRequestHash(hash);
        entities.persist(entry);
        entities.flush(); // The insert trigger allocates the number inside this transaction.

        var columns = journals.columns(journal);
        var cells = fields.build(access, actor, entry, columns, request);
        cells.forEach(entities::persist);
        var role = access.role().name().toLowerCase(Locale.ROOT);
        for (var cell : cells) {
            if ("confirmation".equals(cell.getFieldType()) && "filled".equals(cell.getState())) {
                confirm(cell, access.memberUid(), actor.getFullName(), role);
            }
        }
        audit(journal, entry, actor.getFullName(), role, cells);
        entities.flush();
        entities.refresh(entry);
        return detail(journal, entry);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    EntryApi.Page list(JournalAccess access, UUID journalId, int limit, Long cursor) {
        var journal = journals.find(access, journalId, LockModeType.NONE);
        if (limit < 1 || limit > 100 || cursor != null && cursor < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Некорректные параметры пагинации.");
        }
        var page = entries.page(journal, limit + 1, cursor);
        boolean more = page.size() > limit;
        if (more) page = page.subList(0, limit);
        return new EntryApi.Page(entries.details(journal, page),
            more ? page.getLast().getNumber().toString() : null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    EntryApi.Detail get(JournalAccess access, UUID journalId, UUID id) {
        var journal = journals.find(access, journalId, LockModeType.NONE);
        var entry = entities.find(JournalEntry.class, new OrganizationObjectId(access.organizationId(), id));
        if (entry == null || !journalId.equals(entry.getJournalId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Запись недоступна.");
        }
        return detail(journal, entry);
    }

    private EntryApi.Detail detail(Journal journal, JournalEntry entry) {
        return entries.details(journal, List.of(entry)).getFirst();
    }

    private void confirm(EntryCell cell, UUID uid, String name, String role) {
        var confirmation = new CellConfirmation();
        confirmation.setKey(cell.getKey());
        confirmation.setConfirmerUid(uid);
        confirmation.setFullNameSnapshot(name);
        confirmation.setRoleSnapshot(role);
        entities.persist(confirmation);
    }

    private void audit(Journal journal, JournalEntry entry, String name, String role, List<EntryCell> cells) {
        var event = new AuditEvent();
        event.setKey(new OrganizationObjectId(journal.getKey().organizationId(), UUID.randomUUID()));
        event.setJournalId(entry.getJournalId());
        event.setTemplateId(journal.getTemplateId());
        event.setEntryId(entry.getKey().id());
        event.setEventType("entry_created");
        event.setActorUid(entry.getAuthorUid());
        event.setActorNameSnapshot(name);
        event.setActorRoleSnapshot(role);
        event.setRequestId(UUID.randomUUID());
        event.setAfterData(Map.of("number", entry.getNumber(), "schemaVersion", journal.getTemplateVersion(),
            "skippedColumns", cells.stream().filter(c -> "skipped".equals(c.getState()))
                .map(c -> c.getKey().fieldId().toString()).toList()));
        entities.persist(event);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
