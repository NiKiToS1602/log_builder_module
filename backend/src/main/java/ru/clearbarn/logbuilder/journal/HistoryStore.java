package ru.clearbarn.logbuilder.journal;

import jakarta.persistence.EntityManager;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.model.entry.JournalEntry;
import ru.clearbarn.logbuilder.model.journal.Journal;

@Repository
class HistoryStore {
    record Cursor(Instant time, UUID id) {
        static String encode(HistoryApi.Event event) {
            return event.occurredAt() + "_" + event.id();
        }

        static Cursor parse(String value) {
            if (value == null) return null;
            var parts = value.split("_", -1);
            try {
                if (parts.length == 2) {
                    var time = Instant.parse(parts[0]);
                    var id = UUID.fromString(parts[1]);
                    if (time.toString().matches("[0-9]{4}-.*") && id.toString().equals(parts[1])) {
                        return new Cursor(time, id);
                    }
                }
            } catch (IllegalArgumentException | DateTimeException ignored) {
                // All malformed cursors have the same client-facing error.
            }
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST, "Некорректный курсор истории.");
        }
    }

    private record Row(UUID id, Instant time, String type, UUID actor, String name, String role,
                       String column, JournalEntry entry, Map<String, Object> before, Map<String, Object> after) {}

    private final EntityManager entities;
    private final EntryStore entries;

    HistoryStore(EntityManager entities, EntryStore entries) {
        this.entities = entities;
        this.entries = entries;
    }

    // Export keeps the database snapshot, but no managed entries or cells from previous batches.
    void clearBatch() {
        entities.clear();
    }

    HistoryApi.Page page(Journal journal, HistoryApi.Filter filter, int limit, Cursor cursor) {
        var hql = new StringBuilder("""
            select a.key.id, a.occurredAt, a.eventType, a.actorUid, a.actorNameSnapshot, a.actorRoleSnapshot,
                   cast(function('jsonb_extract_path_text', a.afterData, 'columnId') as string), e, a.beforeData, a.afterData
            from AuditEvent a join JournalEntry e on e.key.organizationId = a.key.organizationId
                and e.journalId = a.journalId and e.key.id = a.entryId
            where a.key.organizationId = :org and a.journalId = :journal
                and a.eventType in ('entry_created', 'entry_confirmed', 'entry_corrected')
            """);
        var params = new HashMap<String, Object>();
        params.put("org", journal.getKey().organizationId());
        params.put("journal", journal.getKey().id());
        if (filter.from() != null) {
            hql.append(" and a.occurredAt >= :start");
            params.put("start", filter.from().atStartOfDay().toInstant(ZoneOffset.UTC));
        }
        if (filter.to() != null) {
            hql.append(" and a.occurredAt < :end");
            params.put("end", filter.to().plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC));
        }
        if (filter.actorUid() != null) {
            hql.append(" and a.actorUid = :actor");
            params.put("actor", filter.actorUid());
        }
        if (filter.authorUid() != null) {
            hql.append(" and e.authorUid = :author");
            params.put("author", filter.authorUid());
        }
        if (filter.entryId() != null) {
            hql.append(" and a.entryId = :entry");
            params.put("entry", filter.entryId());
        }
        if (filter.eventType() != null) {
            hql.append(" and a.eventType = :type");
            params.put("type", filter.eventType());
        }
        if (cursor != null) {
            hql.append(" and (a.occurredAt < :time or (a.occurredAt = :time and a.key.id > :id))");
            params.put("time", cursor.time());
            params.put("id", cursor.id());
        }
        // Match the existing audit_journal_history index, including its ascending UUID tie-breaker.
        hql.append(" order by a.occurredAt desc, a.key.id asc");
        var query = entities.createQuery(hql.toString(), Row.class).setMaxResults(limit + 1);
        params.forEach(query::setParameter);
        var rows = query.getResultList();
        boolean more = rows.size() > limit;
        if (more) rows = rows.subList(0, limit);
        var details = entries.details(journal, rows.stream().map(Row::entry).distinct().toList()).stream()
            .collect(Collectors.toMap(EntryApi.Detail::id, Function.identity()));
        var events = rows.stream().map(row -> new HistoryApi.Event(row.id(), row.time(), row.type(),
            row.actor(), row.name(), row.role(), row.column() == null ? null : UUID.fromString(row.column()),
            details.get(row.entry().getKey().id()),
            "entry_corrected".equals(row.type()) ? row.before() : null,
            "entry_corrected".equals(row.type()) ? row.after() : null)).toList();
        return new HistoryApi.Page(events, more ? Cursor.encode(events.getLast()) : null);
    }
}
