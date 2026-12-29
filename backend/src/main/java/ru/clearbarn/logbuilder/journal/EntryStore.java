package ru.clearbarn.logbuilder.journal;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import ru.clearbarn.logbuilder.model.entry.CellConfirmation;
import ru.clearbarn.logbuilder.model.entry.CellId;
import ru.clearbarn.logbuilder.model.entry.EntryCell;
import ru.clearbarn.logbuilder.model.entry.JournalEntry;
import ru.clearbarn.logbuilder.model.journal.Journal;

@Repository
class EntryStore {
    private record CellData(EntryCell cell, CellConfirmation confirmation, BigDecimal min, BigDecimal max,
                            String originalName, String mediaType, Long sizeBytes) {}

    private final EntityManager entities;

    EntryStore(EntityManager entities) {
        this.entities = entities;
    }

    JournalEntry previous(Journal journal, UUID author, String key) {
        return entities.createQuery("""
            from JournalEntry e where e.key.organizationId = :org and e.journalId = :journal
                and e.authorUid = :author and e.idempotencyKey = :key
            """, JournalEntry.class)
            .setParameter("org", journal.getKey().organizationId())
            .setParameter("journal", journal.getKey().id())
            .setParameter("author", author)
            .setParameter("key", key)
            .getSingleResultOrNull();
    }

    CellId previousConfirmation(Journal journal, UUID signer, String key) {
        return entities.createQuery("""
            select s.key from CellConfirmation s
            where s.key.organizationId = :org and s.key.journalId = :journal
                and s.confirmerUid = :signer and s.idempotencyKey = :key
            """, CellId.class)
            .setParameter("org", journal.getKey().organizationId())
            .setParameter("journal", journal.getKey().id())
            .setParameter("signer", signer)
            .setParameter("key", key)
            .getSingleResultOrNull();
    }

    List<JournalEntry> page(Journal journal, int limit, Long cursor) {
        var query = entities.createQuery("""
            from JournalEntry e where e.key.organizationId = :org and e.journalId = :journal
            """ + (cursor == null ? "" : " and e.number < :cursor") + " order by e.number desc", JournalEntry.class)
            .setParameter("org", journal.getKey().organizationId())
            .setParameter("journal", journal.getKey().id())
            .setMaxResults(limit);
        if (cursor != null) query.setParameter("cursor", cursor);
        return query.getResultList();
    }

    List<EntryApi.Detail> details(Journal journal, List<JournalEntry> entries) {
        if (entries.isEmpty()) return List.of();
        var rows = new LinkedHashMap<UUID, EntryApi.Detail>();
        for (var entry : entries) {
            var id = entry.getKey().id();
            rows.put(id, new EntryApi.Detail(id, entry.getNumber(), journal.getTemplateVersion(), entry.getVersion(),
                entry.getAuthorUid(), entry.getCreatedAt(), new LinkedHashMap<>(), new ArrayList<>(),
                new LinkedHashMap<>(), new ArrayList<>()));
        }
        var cells = entities.createQuery("""
            select c, s, f.minValue, f.maxValue, a.originalName, a.mediaType, a.sizeBytes
            from EntryCell c
            left join CellConfirmation s on s.key = c.key
            left join CellAttachment a on a.key = c.key
            join JournalField f on f.key.organizationId = c.key.organizationId and f.key.id = c.key.fieldId
            where c.key.organizationId = :org and c.key.journalId = :journal and c.key.entryId in :ids
            order by f.position
            """, CellData.class)
            .setParameter("org", journal.getKey().organizationId())
            .setParameter("journal", journal.getKey().id())
            .setParameter("ids", rows.keySet())
            .getResultList();
        for (var data : cells) {
            var cell = data.cell();
            var fieldId = cell.getKey().fieldId();
            var row = rows.get(cell.getKey().entryId());
            row.states().put(fieldId, cell.getState());
            row.values().put(fieldId, value(data));
            if ("skipped".equals(cell.getState())) row.skippedColumns().add(fieldId);
            var number = cell.getNumberValue();
            var min = data.min();
            var max = data.max();
            if (number != null && (min != null && number.compareTo(min) < 0
                    || max != null && number.compareTo(max) > 0)) {
                row.warnings().add(new EntryApi.Warning(fieldId, "OUT_OF_RANGE"));
            }
        }
        return List.copyOf(rows.values());
    }

    private static Object value(CellData data) {
        var cell = data.cell();
        var confirmation = data.confirmation();
        if (!"filled".equals(cell.getState())) return null;
        return switch (cell.getFieldType()) {
            case "text", "comment", "select" -> cell.getTextValue();
            case "number", "sequence" -> cell.getNumberValue();
            case "boolean", "checkbox" -> cell.getBooleanValue();
            case "date", "next_entry_date" -> cell.getDateValue();
            case "employee" -> cell.getMemberUid();
            case "location" -> cell.getLocationId();
            case "confirmation" -> new EntryApi.Confirmation(confirmation.getConfirmerUid(),
                confirmation.getFullNameSnapshot(), confirmation.getRoleSnapshot(), confirmation.getConfirmedAt());
            case "image" -> new EntryApi.Attachment(data.originalName(), data.mediaType(), data.sizeBytes());
            default -> throw new IllegalStateException("Unknown field type");
        };
    }
}
