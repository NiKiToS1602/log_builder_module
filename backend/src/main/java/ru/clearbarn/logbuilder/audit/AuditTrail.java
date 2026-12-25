package ru.clearbarn.logbuilder.audit;

import jakarta.persistence.EntityManager;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.access.JournalAccess;
import ru.clearbarn.logbuilder.model.audit.AuditEvent;
import ru.clearbarn.logbuilder.model.directory.DirectoryMember;
import ru.clearbarn.logbuilder.model.directory.MemberId;
import ru.clearbarn.logbuilder.model.journal.Journal;
import ru.clearbarn.logbuilder.model.shared.OrganizationObjectId;
import ru.clearbarn.logbuilder.model.template.JournalTemplate;

@Component
@Transactional(propagation = Propagation.MANDATORY)
public class AuditTrail {
    public record Action(long organizationId, UUID uid, String name, String role, Long primaryLocationId,
                         UUID requestId) {}

    private final EntityManager entities;

    public AuditTrail(EntityManager entities) {
        this.entities = entities;
    }

    // One verified actor and correlation ID for all events produced by the same mutation.
    public Action begin(JournalAccess access) {
        var member = entities.find(DirectoryMember.class, new MemberId(access.organizationId(), access.memberUid()));
        if (member == null || member.getIsRemoved() || !"active".equals(member.getStatus())
                || member.getFullName() == null || member.getFullName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Профиль сотрудника недоступен в каталоге.");
        }
        return new Action(access.organizationId(), access.memberUid(), member.getFullName(),
            access.role().name().toLowerCase(Locale.ROOT), member.getPrimaryLocationId(), UUID.randomUUID());
    }

    public void template(Action action, JournalTemplate template, String type,
                         Map<String, Object> before, Map<String, Object> after) {
        var event = event(action, template.getKey(), type, before, after);
        event.setTemplateId(template.getKey().id());
        entities.persist(event);
    }

    public void journal(Action action, Journal journal, UUID entryId, String type,
                        Map<String, Object> before, Map<String, Object> after) {
        var event = event(action, journal.getKey(), type, before, after);
        event.setTemplateId(journal.getTemplateId());
        event.setJournalId(journal.getKey().id());
        event.setEntryId(entryId);
        entities.persist(event);
    }

    private AuditEvent event(Action action, OrganizationObjectId target, String type,
                             Map<String, Object> before, Map<String, Object> after) {
        if (action.organizationId() != target.organizationId()) {
            throw new IllegalArgumentException("Audit target belongs to another organization");
        }
        var event = new AuditEvent();
        event.setKey(new OrganizationObjectId(action.organizationId(), UUID.randomUUID()));
        event.setActorUid(action.uid());
        event.setActorNameSnapshot(action.name());
        event.setActorRoleSnapshot(action.role());
        event.setRequestId(action.requestId());
        event.setEventType(type);
        event.setBeforeData(before);
        event.setAfterData(after);
        return event;
    }
}
