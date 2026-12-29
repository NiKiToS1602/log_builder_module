package ru.clearbarn.logbuilder.journal;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.access.JournalAccess;
import ru.clearbarn.logbuilder.directory.BranchTimeZones;
import ru.clearbarn.logbuilder.audit.AuditTrail;
import ru.clearbarn.logbuilder.model.entry.CellAttachment;
import ru.clearbarn.logbuilder.model.entry.CellConfirmation;
import ru.clearbarn.logbuilder.model.entry.CellId;
import ru.clearbarn.logbuilder.model.entry.EntryCell;
import ru.clearbarn.logbuilder.model.entry.JournalEntry;
import ru.clearbarn.logbuilder.model.journal.Journal;
import ru.clearbarn.logbuilder.model.shared.OrganizationObjectId;

@Service
class EntryService {
    private final BranchTimeZones zones;
    private final JournalStore journals;
    private final EntryStore entries;
    private final EntryFields fields;
    private final EntityManager entities;
    private final AuditTrail audit;

    EntryService(BranchTimeZones zones, JournalStore journals, EntryStore entries, EntryFields fields, EntityManager entities, AuditTrail audit) {
        this.zones = zones;
        this.journals = journals;
        this.entries = entries;
        this.fields = fields;
        this.entities = entities;
        this.audit = audit;
    }

    // Decode outside the write transaction, after checking access to the journal.
    Map<String, EntryImage> readImages(JournalAccess access, UUID journalId, Map<String, List<MultipartFile>> files) {
        journals.find(access, journalId, LockModeType.NONE);
        var images = new HashMap<String, EntryImage>();
        files.forEach((id, parts) -> {
            if (parts.size() != 1) throw EntryRequest.invalid("Передайте каждую часть запроса один раз.");
            if (!"entry".equals(id)) images.put(id, EntryImage.read(parts.getFirst()));
        });
        return images;
    }

    private static void validateKey(String key) {
        if (!key.matches("[!-~]{1,128}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Некорректный Idempotency-Key.");
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    EntryApi.Detail create(JournalAccess access, UUID journalId, String key, EntryApi.Create request,
                           Map<String, EntryImage> images) {
        validateKey(key);
        // Serialize with other writers and journal closure before checking the request key.
        var journal = journals.find(access, journalId, LockModeType.PESSIMISTIC_WRITE);
        String hash = EntryRequest.hash(request, images);
        var previous = entries.previous(journal, access.memberUid(), key);
        if (previous != null) {
            if (!hash.equals(previous.getRequestHash())) throw conflict("Этот ключ использован для другого запроса.");
            return detail(journal, previous);
        }
        if (!"active".equals(journal.getStatus())) throw conflict("Запись доступна только в активном журнале.");
        if (!journal.getTemplateVersion().equals(request.schemaVersion())) throw conflict("Версия схемы не совпадает.");

        var actor = audit.begin(access);
        var entry = new JournalEntry();
        entry.setKey(new OrganizationObjectId(access.organizationId(), UUID.randomUUID()));
        entry.setJournalId(journalId);
        entry.setAuthorUid(access.memberUid());
        entry.setIdempotencyKey(key);
        entry.setRequestHash(hash);
        entities.persist(entry);
        entities.flush(); // The insert trigger allocates the number inside this transaction.

        var columns = journals.columns(journal);
        var cells = fields.build(access, actor.primaryLocationId(), entry, columns, request, images.keySet(),
            entry.getCreatedAt().atZone(zones.zone(access, journal.getLocationId())).toLocalDate());
        cells.forEach(entities::persist);
        var signatures = new ArrayList<CellConfirmation>();
        for (var cell : cells) {
            if (!"filled".equals(cell.getState())) continue;
            if ("confirmation".equals(cell.getFieldType())) {
                signatures.add(sign(cell, actor, null));
            } else if ("image".equals(cell.getFieldType())) {
                entities.persist(images.get(cell.getKey().fieldId().toString()).attachment(cell.getKey()));
            }
        }
        entities.flush();
        entities.refresh(entry);
        var saved = detail(journal, entry);
        // Snapshot the normalized API values. Attachments here contain metadata only.
        audit.journal(actor, journal, saved.id(), "entry_created", null,
            Map.of("number", saved.number(), "schemaVersion", saved.schemaVersion(),
                "authorUid", saved.authorUid(), "createdAt", saved.createdAt().toString(),
                "values", saved.values(), "states", saved.states(), "skippedColumns", saved.skippedColumns(),
                "imageColumns", images.keySet().stream().sorted().toList()));
        signatures.forEach(signature -> recordConfirmation(actor, journal, signature, "on_entry"));
        return saved;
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
        return detail(journal, entry(access, journalId, id));
    }

    @Transactional(readOnly = true)
    CellAttachment image(JournalAccess access, UUID journalId, UUID id, UUID columnId) {
        journals.find(access, journalId, LockModeType.NONE);
        var attachment = entities.find(CellAttachment.class, new CellId(access.organizationId(), journalId, id, columnId));
        if (attachment == null || attachment.getContent() == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Изображение недоступно.");
        }
        return attachment;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    EntryApi.Detail confirm(JournalAccess access, UUID journalId, UUID id, UUID columnId, String key) {
        var journal = journals.find(access, journalId, LockModeType.PESSIMISTIC_WRITE);
        var entry = entry(access, journalId, id);
        var cellId = new CellId(access.organizationId(), journalId, id, columnId);
        // A retry only reads a committed signature, even if the journal has since closed.
        if (key != null) {
            validateKey(key);
            var previous = entries.previousConfirmation(journal, access.memberUid(), key);
            if (previous != null) {
                if (!previous.equals(cellId)) throw conflict("Этот ключ использован для другой ячейки.");
                return detail(journal, entry);
            }
        }
        if (!"active".equals(journal.getStatus())) throw conflict("Журнал закрыт.");
        var cell = entities.find(EntryCell.class, cellId);
        if (cell == null || !"confirmation".equals(cell.getFieldType())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ячейка подтверждения недоступна.");
        }
        if (!"pending".equals(cell.getState())) throw conflict("Подтверждение уже выполнено или пропущено.");
        var field = journals.columns(journal).stream().filter(c -> columnId.equals(c.id())).findFirst().orElseThrow();
        if (!EntryFields.canConfirm(access, field, entry.getAuthorUid())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Нет права подтвердить эту запись.");
        }
        var actor = audit.begin(access);
        cell.setState("filled");
        var signature = sign(cell, actor, key);
        entities.flush();
        recordConfirmation(actor, journal, signature, "deferred");
        return detail(journal, entry);
    }

    private JournalEntry entry(JournalAccess access, UUID journalId, UUID id) {
        var entry = entities.find(JournalEntry.class, new OrganizationObjectId(access.organizationId(), id));
        if (entry == null || !journalId.equals(entry.getJournalId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Запись недоступна.");
        }
        return entry;
    }

    private EntryApi.Detail detail(Journal journal, JournalEntry entry) {
        return entries.details(journal, List.of(entry)).getFirst();
    }

    private CellConfirmation sign(EntryCell cell, AuditTrail.Action actor, String key) {
        var confirmation = new CellConfirmation();
        confirmation.setKey(cell.getKey());
        confirmation.setConfirmerUid(actor.uid());
        confirmation.setIdempotencyKey(key);
        confirmation.setFullNameSnapshot(actor.name());
        confirmation.setRoleSnapshot(actor.role());
        entities.persist(confirmation);
        return confirmation;
    }

    private void recordConfirmation(AuditTrail.Action actor, Journal journal, CellConfirmation signature, String timing) {
        var columnId = signature.getKey().fieldId();
        audit.journal(actor, journal, signature.getKey().entryId(), "entry_confirmed",
            "deferred".equals(timing) ? Map.of("columnId", columnId, "state", "pending") : null,
            Map.of("columnId", columnId, "state", "filled", "timing", timing,
                "confirmerUid", signature.getConfirmerUid(), "confirmedAt", signature.getConfirmedAt().toString()));
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
