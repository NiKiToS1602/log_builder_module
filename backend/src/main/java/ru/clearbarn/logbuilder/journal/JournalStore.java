package ru.clearbarn.logbuilder.journal;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.TypedQuery;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.access.JournalAccess;
import ru.clearbarn.logbuilder.model.journal.Journal;
import ru.clearbarn.logbuilder.model.journal.JournalField;
import ru.clearbarn.logbuilder.model.shared.FieldApproverId;

@Repository
class JournalStore {
    private final EntityManager entities;

    JournalStore(EntityManager entities) {
        this.entities = entities;
    }

    private TypedQuery<Journal> visible(JournalAccess access, String condition) {
        return entities.createQuery("""
            select j from Journal j
            where j.key.organizationId = :organization and j.deletedAt is null
              and (j.status <> 'draft' or (:editor = true and j.createdByUid = :actor))
              and (j.locationId in :locations or (j.status = 'draft' and j.locationId is null))
            """ + condition, Journal.class)
            .setParameter("organization", access.organizationId())
            .setParameter("locations", access.allowedLocationIds())
            .setParameter("editor", access.role() != JournalAccess.Role.EMPLOYEE)
            .setParameter("actor", access.memberUid());
    }

    List<Journal> list(JournalAccess access, int offset, int limit, boolean includeArchived, String status) {
        return visible(access, """
              and (:includeArchived = true or j.status not in ('archived','completed'))
              and (:status = 'all' or j.status = :status)
            order by j.createdAt desc, j.key.id desc
            """)
            .setParameter("includeArchived", includeArchived)
            .setParameter("status", status)
            .setFirstResult(offset)
            .setMaxResults(limit)
            .getResultList();
    }

    Journal find(JournalAccess access, UUID id, LockModeType lock) {
        if (access == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Требуется вход.");
        if (!access.allowedLocationIds().isEmpty()) {
            var journal = visible(access, "and j.key.id = :id")
                .setParameter("id", id)
                .setLockMode(lock)
                .getSingleResultOrNull();
            if (journal != null) return journal;
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Журнал недоступен.");
    }

    boolean activeNameTaken(Journal journal) {
        var key = journal.getKey();
        lockName(journal, journal.getName().strip());
        return (Boolean) entities.createNativeQuery("""
            select exists(select from journal where organization_id=:org and location_id=:location
                and id<>:id and status='active' and deleted_at is null and lower(btrim(name))=lower(:name))
            """, Boolean.class)
            .setParameter("org", key.organizationId()).setParameter("location", journal.getLocationId())
            .setParameter("id", key.id()).setParameter("name", journal.getName().strip()).getSingleResult();
    }

    private void lockName(Journal journal, String name) {
        // Serialize competing creates, renames and activations without invalidating legacy duplicate names.
        var key = journal.getKey();
        entities.createNativeQuery("select pg_advisory_xact_lock(hashtextextended(lower(:name), :org))")
            .setParameter("org", key.organizationId()).setParameter("name", name).getSingleResult();
    }

    boolean nameTaken(Journal journal, String name) {
        var key = journal.getKey();
        lockName(journal, name);
        return (Boolean) entities.createNativeQuery("""
            select exists(select from journal where organization_id=:org and id<>:id
                and status in ('draft','active') and deleted_at is null and lower(btrim(name))=lower(:name))
            """, Boolean.class)
            .setParameter("org", key.organizationId()).setParameter("id", key.id())
            .setParameter("name", name).getSingleResult();
    }

    boolean hasEntries(Journal journal) {
        return (Boolean) entities.createNativeQuery("""
            select exists(select from journal_entry where organization_id=:org and journal_id=:id)
            """, Boolean.class)
            .setParameter("org", journal.getKey().organizationId()).setParameter("id", journal.getKey().id())
            .getSingleResult();
    }

    boolean hasUnresolvedConfirmations(Journal journal) {
        return (Boolean) entities.createNativeQuery("""
            select exists (
                select from entry_cell
                where organization_id = :organization and journal_id = :journal
                  and field_type = 'confirmation' and state not in ('filled', 'skipped')
            )
            """, Boolean.class)
            .setParameter("organization", journal.getKey().organizationId())
            .setParameter("journal", journal.getKey().id())
            .getSingleResult();
    }

    List<JournalApi.Column> columns(Journal journal) {
        var fields = entities.createQuery("""
            select f from JournalField f
            where f.key.organizationId = :organization and f.journalId = :journal
            order by f.position
            """, JournalField.class)
            .setParameter("organization", journal.getKey().organizationId())
            .setParameter("journal", journal.getKey().id())
            .getResultList();

        boolean hasSelectedApprovers = fields.stream()
            .anyMatch(field -> "selected_members".equals(field.getConfirmationRule()));
        Map<UUID, List<UUID>> approvers = hasSelectedApprovers ? approvers(journal) : Map.of();
        return fields.stream()
            .map(field -> JournalApi.Column.from(field, approvers.getOrDefault(field.getKey().id(), List.of())))
            .toList();
    }

    private Map<UUID, List<UUID>> approvers(Journal journal) {
        var approvers = new HashMap<UUID, List<UUID>>();
        entities.createQuery("""
            select a.key from JournalFieldApprover a
            where a.key.organizationId = :organization and a.key.fieldId in (
                select f.key.id from JournalField f
                where f.key.organizationId = :organization and f.journalId = :journal
            )
            order by a.key.memberUid
            """, FieldApproverId.class)
            .setParameter("organization", journal.getKey().organizationId())
            .setParameter("journal", journal.getKey().id())
            .getResultList()
            .forEach(key -> approvers.computeIfAbsent(key.fieldId(), id -> new ArrayList<>()).add(key.memberUid()));
        return approvers;
    }
}
