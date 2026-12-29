package ru.clearbarn.logbuilder.template;

import jakarta.persistence.EntityManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import ru.clearbarn.logbuilder.model.shared.FieldApproverId;
import ru.clearbarn.logbuilder.model.shared.OrganizationObjectId;
import ru.clearbarn.logbuilder.model.template.JournalTemplate;
import ru.clearbarn.logbuilder.model.template.TemplateField;
import ru.clearbarn.logbuilder.model.template.TemplateFieldApprover;
import ru.clearbarn.logbuilder.template.TemplateApi.TemplateColumn;

@Repository
class TemplateStore {
    private final EntityManager entities;

    TemplateStore(EntityManager entities) {
        this.entities = entities;
    }

    List<JournalTemplate> list(long organization, int offset, int limit, boolean includeArchived) {
        return entities.createQuery("""
            select t from JournalTemplate t
            where t.key.organizationId = :organization and (:includeArchived = true or t.status = 'active')
            order by t.name, t.key.id
            """, JournalTemplate.class)
            .setParameter("organization", organization)
            .setParameter("includeArchived", includeArchived)
            .setFirstResult(offset)
            .setMaxResults(limit)
            .getResultList();
    }

    boolean activeMembers(long organization, Set<UUID> uids) {
        return uids.isEmpty() || entities.createQuery("""
            select count(m) from DirectoryMember m
            where m.key.organizationId = :organization and m.key.memberUid in :uids
              and m.status = 'active' and m.isRemoved = false
            """, Long.class)
            .setParameter("organization", organization)
            .setParameter("uids", uids)
            .getSingleResult() == uids.size();
    }

    List<TemplateColumn> columns(OrganizationObjectId key) {
        var fields = entities.createQuery("""
            select f from TemplateField f
            where f.key.organizationId = :organization and f.templateId = :template
            order by f.position
            """, TemplateField.class)
            .setParameter("organization", key.organizationId())
            .setParameter("template", key.id())
            .getResultList();

        Map<UUID, List<UUID>> approvers = new HashMap<>();
        if (fields.stream().anyMatch(field -> "selected_members".equals(field.getConfirmationRule()))) {
            entities.createQuery("""
                select a from TemplateFieldApprover a
                where a.key.organizationId = :organization and a.key.fieldId in (
                    select f.key.id from TemplateField f
                    where f.key.organizationId = :organization and f.templateId = :template
                )
                order by a.key.memberUid
                """, TemplateFieldApprover.class)
                .setParameter("organization", key.organizationId())
                .setParameter("template", key.id())
                .getResultList().forEach(a -> approvers
                    .computeIfAbsent(a.getKey().fieldId(), id -> new ArrayList<>()).add(a.getKey().memberUid()));
        }
        return fields.stream().map(f -> new TemplateColumn(
            f.getKey().id(), f.getPosition(), f.getName(), f.getType(), f.getRequired(), f.getPlaceholder(),
            f.getFillMode(), f.getMinValue(), f.getMaxValue(), f.getConfirmationRule(), f.getConfirmationTiming(),
            approvers.getOrDefault(f.getKey().id(), List.of()), f.getDescription(), f.getOptions()
        )).toList();
    }

    void saveColumns(OrganizationObjectId key, List<TemplateColumn> previous, List<TemplateColumn> columns) {
        // The previous fields and approvers are already managed by this transaction.
        var remaining = new HashSet<UUID>();
        var approvers = new HashSet<FieldApproverId>();
        for (var old : previous) {
            remaining.add(old.id());
            for (var uid : old.approverUids()) {
                approvers.add(new FieldApproverId(key.organizationId(), old.id(), uid));
            }
        }
        for (var column : columns) {
            var fieldKey = new OrganizationObjectId(key.organizationId(), column.id());
            boolean existing = remaining.remove(column.id());
            var field = existing ? entities.getReference(TemplateField.class, fieldKey) : new TemplateField();
            if (!existing) {
                field.setKey(fieldKey);
                field.setTemplateId(key.id());
            }
            field.setPosition(column.position());
            field.setName(column.name());
            field.setType(column.type());
            field.setRequired(column.required());
            field.setPlaceholder(column.placeholder());
            field.setDescription(column.description());
            field.setOptions(column.options());
            field.setFillMode(column.fillMode());
            field.setMinValue(column.minValue());
            field.setMaxValue(column.maxValue());
            field.setConfirmationRule(column.confirmationRule());
            field.setConfirmationTiming(column.confirmationTiming());
            if (!existing) {
                entities.persist(field);
            }
            for (var uid : column.approverUids()) {
                var id = new FieldApproverId(key.organizationId(), column.id(), uid);
                if (!approvers.remove(id)) {
                    var approver = new TemplateFieldApprover();
                    approver.setKey(id);
                    entities.persist(approver);
                }
            }
        }
        for (var id : approvers) {
            entities.remove(entities.getReference(TemplateFieldApprover.class, id));
        }
        for (var id : remaining) {
            entities.remove(entities.getReference(TemplateField.class, new OrganizationObjectId(key.organizationId(), id)));
        }
    }
}
