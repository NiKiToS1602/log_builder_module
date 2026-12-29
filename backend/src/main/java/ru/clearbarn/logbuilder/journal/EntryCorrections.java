package ru.clearbarn.logbuilder.journal;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.access.JournalAccess;
import ru.clearbarn.logbuilder.audit.AuditTrail;
import ru.clearbarn.logbuilder.model.entry.CellAttachment;
import ru.clearbarn.logbuilder.model.entry.JournalEntry;
import ru.clearbarn.logbuilder.model.shared.OrganizationObjectId;

import static ru.clearbarn.logbuilder.journal.EntryRequest.invalid;

@Service
class EntryCorrections {
    private final JournalStore journals;
    private final EntryStore entries;
    private final EntryFields fields;
    private final EntityManager entities;
    private final AuditTrail audit;

    EntryCorrections(JournalStore journals, EntryStore entries, EntryFields fields, EntityManager entities, AuditTrail audit) {
        this.journals = journals;
        this.entries = entries;
        this.fields = fields;
        this.entities = entities;
        this.audit = audit;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    EntryApi.Detail correct(JournalAccess access, UUID journalId, UUID id, EntryApi.Correction change,
                            Map<String, EntryImage> images) {
        // Confirmation, closure and correction all acquire this lock before inspecting the row.
        var journal = journals.find(access, journalId, LockModeType.PESSIMISTIC_WRITE);
        if (access.role() != JournalAccess.Role.MANAGER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Исправлять записи может только менеджер.");
        }
        var entry = entities.find(JournalEntry.class, new OrganizationObjectId(access.organizationId(), id));
        if (entry == null || !journalId.equals(entry.getJournalId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Запись недоступна.");
        }
        if (!"active".equals(journal.getStatus()) || !entry.getVersion().equals(change.version())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Журнал закрыт или версия записи изменилась.");
        }
        var before = entries.details(journal, List.of(entry)).getFirst();
        if (before.values().values().stream().anyMatch(EntryApi.Confirmation.class::isInstance)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "У записи уже есть подпись.");
        }
        var actor = audit.begin(access);
        var ids = new HashSet<>(change.values().keySet());
        ids.addAll(images.keySet());
        if (change.skippedColumns() != null) ids.addAll(change.skippedColumns());
        if (ids.isEmpty()) throw invalid("Выберите поля для исправления.");
        var columns = journals.columns(journal).stream().filter(c -> ids.contains(c.id().toString())).toList();
        if (columns.stream().anyMatch(c -> !"manual".equals(c.fillMode())
                || "sequence".equals(c.type()) || "confirmation".equals(c.type()))) {
            throw invalid("Нельзя менять подписи, номер или автоматические поля.");
        }
        var input = new EntryApi.Create(before.schemaVersion(), change.values(), change.skippedColumns(), null);
        for (var cell : fields.build(access, null, entry, columns, input, images.keySet(), null)) {
            if ("image".equals(cell.getFieldType())) {
                var old = entities.find(CellAttachment.class, cell.getKey());
                var image = images.get(cell.getKey().fieldId().toString());
                if (old != null) entities.remove(old);
                if (old != null && image != null) entities.flush();
                if (image != null) entities.persist(image.attachment(cell.getKey()));
            }
            entities.merge(cell);
        }
        entry.setUpdatedAt(Instant.now());
        entities.flush();
        var after = entries.details(journal, List.of(entry)).getFirst();
        audit.journal(actor, journal, id, "entry_corrected", snapshot(before),
            Map.of("reason", change.reason().strip(), "version", after.version(),
                "values", after.values(), "states", after.states()));
        return after;
    }

    private static Map<String, Object> snapshot(EntryApi.Detail entry) {
        return Map.of("version", entry.version(), "values", entry.values(), "states", entry.states());
    }
}
