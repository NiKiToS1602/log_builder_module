package ru.clearbarn.logbuilder;

import jakarta.persistence.EntityManagerFactory;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import ru.clearbarn.logbuilder.access.JournalAccess;
import ru.clearbarn.logbuilder.access.JournalAccess.Role;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static ru.clearbarn.logbuilder.access.JournalAccess.REQUEST_ATTRIBUTE;

@SpringBootTest(properties = {"clearbarn.oidc.enabled=false", "clearbarn.directory.enabled=false",
    "clearbarn.directory.local-preview.enabled=false"})
@AutoConfigureMockMvc
@Import(LogBuilderApplicationTests.Database.class)
class JournalApiTests {
    private static final String API = "/api/v1/journals";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate sql;
    @Autowired TransactionTemplate transactions;
    @Autowired ObjectMapper json;
    @Autowired EntityManagerFactory entityManagerFactory;

    @Test
    void publishesJournalOperationsInOpenApi() throws Exception {
        mvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.paths['/api/v1/journals'].get").exists())
            .andExpect(jsonPath("$.paths['/api/v1/journals'].post.responses['201']").exists())
            .andExpect(jsonPath("$.paths['/api/v1/journals/{id}'].get").exists())
            .andExpect(jsonPath("$.paths['/api/v1/journals/{id}'].put").exists())
            .andExpect(jsonPath("$.paths['/api/v1/journals/{id}/activate'].post").exists())
            .andExpect(jsonPath("$.paths['/api/v1/journals/{id}/complete'].post").exists())
            .andExpect(jsonPath("$.paths['/api/v1/directory/options'].get").exists())
            .andExpect(jsonPath("$.paths['/api/v1/journals/{id}/resume'].post").exists())
            .andExpect(jsonPath("$.paths['/api/v1/journals/{id}/restore'].post").exists())
            .andExpect(jsonPath("$.paths['/api/v1/templates/system'].get").exists())
            .andExpect(jsonPath("$.paths['/api/v1/directory/locations/{locationId}/time-zone'].put").exists())
            .andExpect(jsonPath("$.paths['/api/v1/journals/{journalId}/entries/{id}'].patch.requestBody.content['application/json']").exists())
            .andExpect(jsonPath("$.paths['/api/v1/journals/{journalId}/entries/{id}'].patch.requestBody.content['multipart/form-data']").exists())
            .andExpect(jsonPath("$.paths['/api/v1/journals/{journalId}/entries'].post.requestBody.content['multipart/form-data']").exists())
            .andExpect(jsonPath("$.paths['/api/v1/journals/{journalId}/history/export.{format}'].get.responses['200'].content['application/pdf']").exists())
            .andExpect(jsonPath("$.components.schemas.EntryCorrection.properties.reason").exists())
            .andExpect(jsonPath("$.components.schemas.EntryDetail.properties.version").exists())
            .andExpect(jsonPath("$.components.schemas.HistoryPage.properties.items").exists())
            .andExpect(jsonPath("$.paths['/api/v1/journals/{id}'].delete.responses['204']").exists());
    }

    @Test
    void createsReadsUpdatesAndArchivesJournalWithHistory() throws Exception {
        var fixture = seed(101);
        var access = fixture.access(Role.MANAGER, 1L);
        var created = mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, access)
                .contentType("application/json").content(createBody(fixture, 1, 0)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.journal.name").value("Контроль"))
            .andExpect(jsonPath("$.journal.version").value(0))
            .andExpect(jsonPath("$.journal.status").value("active"))
            .andExpect(jsonPath("$.columns[0].name").value("Комментарий"))
            .andExpect(jsonPath("$.columns[1].approverUids[0]").value(fixture.member().toString()))
            .andReturn();

        String id = journalId(created).toString();
        String url = API + "/" + id;
        assertEquals(url, created.getResponse().getHeader("Location"));
        sql.update("update template_field set name='Новое поле' where template_id=? and position=0", fixture.template());
        mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.columns[0].name").value("Комментарий"));

        UUID entry = UUID.randomUUID();
        transactions.executeWithoutResult(tx -> {
            sql.update("""
                insert into journal_entry (organization_id, id, journal_id, author_uid) values (?, ?, ?::uuid, ?)
                """, fixture.organization(), entry, id, fixture.member());
            sql.update("""
                insert into entry_cell (organization_id, journal_id, entry_id, field_id, field_type, state)
                select organization_id, journal_id, ?, id, type, 'skipped' from journal_field
                where organization_id=? and journal_id=?::uuid
                """, entry, fixture.organization(), id);
        });

        mvc.perform(put(url).requestAttr(REQUEST_ATTRIBUTE, access)
                .contentType("application/json").content(updateBody(fixture, 0)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.journal.name").value("Переименован"))
            .andExpect(jsonPath("$.journal.responsibleUid").value(fixture.member().toString()))
            .andExpect(jsonPath("$.journal.version").value(1));

        mvc.perform(put(url).requestAttr(REQUEST_ATTRIBUTE, access)
                .contentType("application/json").content(updateBody(fixture, 0)))
            .andExpect(status().isConflict());
        mvc.perform(delete(url).requestAttr(REQUEST_ATTRIBUTE, access).param("version", "0"))
            .andExpect(status().isConflict());

        mvc.perform(delete(url).requestAttr(REQUEST_ATTRIBUTE, access).param("version", "1"))
            .andExpect(status().isNoContent());
        mvc.perform(delete(url).requestAttr(REQUEST_ATTRIBUTE, access).param("version", "1"))
            .andExpect(status().isNoContent());
        mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.journal.status").value("archived"))
            .andExpect(jsonPath("$.journal.version").value(2))
            .andExpect(jsonPath("$.journal.archivedAt").isString())
            .andExpect(jsonPath("$.columns[0].name").value("Комментарий"));
        mvc.perform(put(url).requestAttr(REQUEST_ATTRIBUTE, access)
                .contentType("application/json").content(updateBody(fixture, 2)))
            .andExpect(status().isConflict());

        mvc.perform(get(API).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get(API).requestAttr(REQUEST_ATTRIBUTE, access).param("includeArchived", "true"))
            .andExpect(jsonPath("$.items[0].id").value(id));

        assertEquals(2, sql.queryForObject("select count(*) from entry_cell where entry_id=?", Integer.class, entry));
        assertEquals(
            List.of("journal_created", "journal_updated", "journal_archived"),
            sql.queryForList("""
                select event_type from audit_event where organization_id=? and journal_id=?::uuid
                order by (after_data->>'version')::bigint
                """, String.class, fixture.organization(), id)
        );
        assertEquals("active", sql.queryForObject("""
            select before_data->>'status' from audit_event
            where organization_id=? and journal_id=?::uuid and event_type='journal_archived'
            """, String.class, fixture.organization(), id));
    }

    @Test
    void rejectsArchiveUntilDeferredConfirmationIsResolved() throws Exception {
        var fixture = seed(108);
        var access = fixture.access(Role.MANAGER, 1L);
        var journal = insertJournal(fixture, 1, "00000000-0000-4000-8000-000000000008");
        var entry = insertPendingEntry(fixture, journal);
        String url = API + "/" + journal;

        transition(access, url, "complete", 0).andExpect(status().isConflict());
        mvc.perform(delete(url).requestAttr(REQUEST_ATTRIBUTE, access).param("version", "0"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.detail").value("Подтвердите все записи перед архивацией журнала."));
        mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.journal.status").value("active"))
            .andExpect(jsonPath("$.journal.version").value(0));
        assertEquals(0, sql.queryForObject(
            "select count(*) from audit_event where organization_id=? and journal_id=?",
            Integer.class, fixture.organization(), journal));

        confirmEntry(fixture, entry);
        mvc.perform(delete(url).requestAttr(REQUEST_ATTRIBUTE, access).param("version", "0"))
            .andExpect(status().isNoContent());
        mvc.perform(delete(url).requestAttr(REQUEST_ATTRIBUTE, access).param("version", "0"))
            .andExpect(status().isNoContent());
        mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.journal.status").value("archived"))
            .andExpect(jsonPath("$.journal.version").value(1))
            .andExpect(jsonPath("$.journal.archivedAt").isString());
        assertEquals(1, sql.queryForObject(
            "select count(*) from audit_event where organization_id=? and journal_id=? and event_type='journal_archived'",
            Integer.class, fixture.organization(), journal));
        assertEquals(1, sql.queryForObject(
            "select count(*) from cell_confirmation where organization_id=? and entry_id=?",
            Integer.class, fixture.organization(), entry));
    }

    @Test
    void archiveChecksAnEntryCommittedWhileWaitingForTheJournalLock() throws Exception {
        var fixture = seed(109);
        var access = fixture.access(Role.MANAGER, 1L);
        var created = mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, access)
                .contentType("application/json").content("""
                    {"name":"Контроль","templateId":"%s","templateVersion":0,"locationId":1,
                     "startDate":"2026-11-19","schedule":{"frequency":"daily","interval":1}}
                    """.formatted(fixture.template())))
            .andExpect(status().isCreated())
            .andReturn();
        var journal = journalId(created);
        String url = API + "/" + journal;
        UUID entry;
        try (var executor = Executors.newSingleThreadExecutor()) {
            var archive = new FutureTask<>(() ->
                mvc.perform(delete(url).requestAttr(REQUEST_ATTRIBUTE, access).param("version", "0"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.detail").value("Подтвердите все записи перед архивацией журнала."))
                    .andReturn());
            entry = transactions.execute(tx -> {
                var pendingEntry = insertPendingEntry(fixture, journal);
                int writerPid = sql.queryForObject("select pg_backend_pid()", Integer.class);
                executor.execute(archive);
                waitForBlockedRequest(writerPid);
                return pendingEntry;
            });
            archive.get(10, TimeUnit.SECONDS);
        }
        confirmEntry(fixture, entry);

        mvc.perform(delete(url).requestAttr(REQUEST_ATTRIBUTE, access).param("version", "0"))
            .andExpect(status().isNoContent());
        mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.journal.status").value("archived"))
            .andExpect(jsonPath("$.schedule.frequency").value("daily"))
            .andExpect(jsonPath("$.columns[1].approverUids[0]").value(fixture.member().toString()));
        assertThrows(DataIntegrityViolationException.class, () -> insertPendingEntry(fixture, journal));
        assertThrows(DataIntegrityViolationException.class, () -> sql.update(
            "delete from journal_schedule where organization_id=? and journal_id=?", fixture.organization(), journal));
        assertEquals(1, sql.queryForObject("select count(*) from journal_entry where organization_id=? and journal_id=?",
            Integer.class, fixture.organization(), journal));
    }

    @Test
    void entryWaitingForArchiveRechecksStatusWithoutConsumingNumberOrWritingAudit() throws Exception {
        var fixture = seed(5903);
        var access = fixture.access(Role.MANAGER, 1L);
        var id = insertJournal(fixture, 1, UUID.randomUUID().toString());
        var url = API + "/" + id;
        try (var pool = Executors.newSingleThreadExecutor()) {
            var write = new FutureTask<>(() -> addEntry(access, url).andExpect(status().isConflict()));
            transactions.executeWithoutResult(tx -> {
                sql.update("update journal set status='archived',archived_at=now() where id=?", id);
                int pid = sql.queryForObject("select pg_backend_pid()", Integer.class);
                pool.execute(write);
                waitForBlockedRequest(pid);
            });
            write.get(10, TimeUnit.SECONDS);
        }
        assertEquals(1L, sql.queryForObject("select next_entry_number from journal where id=?", Long.class, id));
        assertEquals(0, sql.queryForObject("select count(*) from journal_entry where journal_id=?", Integer.class, id));
        assertEquals(0, sql.queryForObject("select count(*) from audit_event where journal_id=?", Integer.class, id));
    }

    @Test
    void oneConcurrentJournalEditWinsAndStaleTransitionsLeaveNoEvents() throws Exception {
        var fixture = seed(5904);
        var access = fixture.access(Role.MANAGER, 1L);
        var id = insertJournal(fixture, 1, UUID.randomUUID().toString());
        var url = API + "/" + id;
        assertEquals(List.of(200, 409), ConcurrentRequests.statuses(
            () -> edit(access, url, updateBody(fixture, 0)),
            () -> edit(access, url, updateBody(fixture, 0).replace("Переименован", "Вторая правка"))));
        transition(access, url, "complete", 0).andExpect(status().isConflict());
        mvc.perform(delete(url).requestAttr(REQUEST_ATTRIBUTE, access).param("version", "0"))
            .andExpect(status().isConflict());
        assertEquals(1, sql.queryForObject("select count(*) from audit_event where journal_id=?", Integer.class, id));
        assertEquals(1, sql.queryForObject("""
            select count(*) from journal j join audit_event a on a.organization_id=j.organization_id and a.journal_id=j.id
            where j.id=? and j.version=1 and j.status='active' and a.event_type='journal_updated'
              and a.before_data->>'version'='0' and a.after_data->>'version'='1' and a.after_data->>'name'=j.name
            """, Integer.class, id));
    }

    @Test
    void identicalJournalIdsInTwoOrganizationsKeepEntriesSignaturesAndAuditSeparate() throws Exception {
        var first = seed(5905);
        var second = seed(5906);
        var id = UUID.randomUUID();
        insertJournal(first, 1, id.toString());
        insertJournal(second, 1, id.toString());
        var url = API + "/" + id;
        var owner = first.access(Role.OWNER, 1L);
        var other = second.access(Role.OWNER, 1L);
        var created = addEntry(owner, url).andExpect(status().isCreated()).andReturn().getResponse();
        var entryUrl = created.getHeader("Location");
        var columnId = sql.queryForObject("""
            select id from journal_field where organization_id=? and journal_id=? and type='confirmation'
            """, UUID.class, first.organization(), id);
        String confirm = entryUrl + "/cells/" + columnId + "/confirm";
        for (var denied : List.of(other, first.access(Role.OWNER, 2L), first.access(Role.OWNER))) {
            mvc.perform(get(entryUrl).requestAttr(REQUEST_ATTRIBUTE, denied)).andExpect(status().isNotFound());
            mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, denied)).andExpect(status().isNotFound());
        }
        mvc.perform(get(url + "/entries").requestAttr(REQUEST_ATTRIBUTE, other)).andExpect(jsonPath("$.items").isEmpty());
        addEntry(other, url).andExpect(status().isCreated()).andExpect(jsonPath("$.number").value(1));
        mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, owner)).andExpect(status().isOk());
        transition(owner, url, "complete", 0).andExpect(status().isOk());
        transition(other, url, "complete", 0).andExpect(status().isConflict());
        assertEquals(List.of("entry_confirmed", "entry_created", "journal_completed"), sql.queryForList("""
            select event_type from audit_event where organization_id=? and journal_id=? and actor_uid=? order by event_type
            """, String.class, first.organization(), id, first.member()));
        assertEquals(List.of("entry_created"), sql.queryForList(
            "select event_type from audit_event where organization_id=? and journal_id=?",
            String.class, second.organization(), id));
    }

    private ResultActions addEntry(JournalAccess access, String journalUrl) throws Exception {
        return mvc.perform(post(journalUrl + "/entries").requestAttr(REQUEST_ATTRIBUTE, access)
            .contentType("application/json").header("Idempotency-Key", "save").content("""
                {"schemaVersion":0,"values":{}}
                """));
    }

    @Test
    void readsJournalWithoutSelectedApproversInThreeStatements() throws Exception {
        var fixture = seed(110);
        transactions.executeWithoutResult(tx -> {
            sql.update("delete from template_field_approver where organization_id=?", fixture.organization());
            sql.update("""
                update template_field set confirmation_rule='manager'
                where organization_id=? and template_id=? and type='confirmation'
                """, fixture.organization(), fixture.template());
        });
        var journal = insertJournal(fixture, 1, "00000000-0000-4000-8000-000000000010");
        var statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean enabled = statistics.isStatisticsEnabled();
        statistics.setStatisticsEnabled(true);
        try {
            long before = statistics.getPrepareStatementCount();
            mvc.perform(get(API + "/" + journal).requestAttr(REQUEST_ATTRIBUTE, fixture.access(Role.MANAGER, 1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns[1].confirmationRule").value("manager"))
                .andExpect(jsonPath("$.columns[1].approverUids").isEmpty());
            assertEquals(3, statistics.getPrepareStatementCount() - before);
        } finally {
            statistics.setStatisticsEnabled(enabled);
        }
    }

    @Test
    void scopesEveryOperationToVerifiedOrganizationLocationsAndRole() throws Exception {
        var fixture = seed(102);
        var other = seed(103);
        var journal = insertJournal(fixture, 1, "00000000-0000-4000-8000-000000000001");
        String url = API + "/" + journal;
        var wrongLocation = fixture.access(Role.OWNER, 2L);
        var wrongOrganization = other.access(Role.OWNER, 1L);
        var employee = fixture.access(Role.EMPLOYEE, 1L);
        var noLocations = fixture.access(Role.OWNER);

        mvc.perform(get(url).header("X-Organization-Id", "102").header("X-Role", "owner"))
            .andExpect(status().isUnauthorized());
        mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, employee)).andExpect(status().isOk());
        mvc.perform(get(API + "/" + UUID.randomUUID()).requestAttr(REQUEST_ATTRIBUTE, employee))
            .andExpect(status().isNotFound());

        for (var denied : List.of(wrongLocation, wrongOrganization, noLocations)) {
            mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, denied)).andExpect(status().isNotFound());
            mvc.perform(put(url).requestAttr(REQUEST_ATTRIBUTE, denied)
                    .contentType("application/json").content(updateBody(fixture, 0)))
                .andExpect(status().isNotFound());
            mvc.perform(delete(url).requestAttr(REQUEST_ATTRIBUTE, denied).param("version", "0"))
                .andExpect(status().isNotFound());
            mvc.perform(get(API).requestAttr(REQUEST_ATTRIBUTE, denied))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        }

        mvc.perform(put(url).requestAttr(REQUEST_ATTRIBUTE, employee)
                .contentType("application/json").content(updateBody(fixture, 0)))
            .andExpect(status().isForbidden());
        mvc.perform(delete(url).requestAttr(REQUEST_ATTRIBUTE, employee).param("version", "0"))
            .andExpect(status().isForbidden());
        mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, employee)
                .contentType("application/json").content(createBody(fixture, 1, 0)))
            .andExpect(status().isForbidden());
        mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, wrongLocation)
                .contentType("application/json").content(createBody(fixture, 1, 0)))
            .andExpect(status().isForbidden());
        mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, wrongOrganization)
                .contentType("application/json").content(createBody(fixture, 1, 0)))
            .andExpect(status().isNotFound());
        assertEquals(0, sql.queryForObject("""
            select count(*) from audit_event where organization_id in (?,?)
            """, Integer.class, fixture.organization(), other.organization()));
    }

    @Test
    void paginatesVisibleJournalsWithDeterministicOrderForEqualTimestamps() throws Exception {
        var fixture = seed(104);
        var first = insertJournal(fixture, 1, "00000000-0000-4000-8000-000000000002");
        var second = insertJournal(fixture, 1, "00000000-0000-4000-8000-000000000001");
        insertJournal(fixture, 2, "00000000-0000-4000-8000-000000000003");
        var access = fixture.access(Role.OWNER, 1L);

        mvc.perform(get(API).requestAttr(REQUEST_ATTRIBUTE, access).param("size", "1"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items.length()").value(1))
            .andExpect(jsonPath("$.items[0].id").value(first.toString()))
            .andExpect(jsonPath("$.hasNext").value(true));
        mvc.perform(get(API).requestAttr(REQUEST_ATTRIBUTE, access).param("size", "1").param("page", "1"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].id").value(second.toString()))
            .andExpect(jsonPath("$.hasNext").value(false));
        mvc.perform(get(API).requestAttr(REQUEST_ATTRIBUTE, access).param("size", "1").param("page", "2"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get(API).requestAttr(REQUEST_ATTRIBUTE, access).param("size", "0"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void savesScheduleWithSnapshotAndVersionsScheduleOnlyEdits() throws Exception {
        var fixture = seed(106);
        var access = fixture.access(Role.MANAGER, 1L);
        var created = mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, access)
                .contentType("application/json").content("""
                    {"name":"Контроль","templateId":"%s","templateVersion":0,"locationId":1,
                     "startDate":"2026-11-19","schedule":{"frequency":"monthly","interval":2,
                     "monthDays":[31,1,1],"lastDay":true,"times":["15:00","08:30"]}}
                    """.formatted(fixture.template())))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.startDate").value("2026-11-19"))
            .andExpect(jsonPath("$.schedule.monthDays[0]").value(1))
            .andExpect(jsonPath("$.schedule.monthDays[1]").value(31))
            .andExpect(jsonPath("$.schedule.times[0]").value("08:30"))
            .andExpect(jsonPath("$.columns[0].name").value("Комментарий"))
            .andReturn();
        var id = journalId(created);
        String url = API + "/" + id;
        mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.schedule.frequency").value("monthly"))
            .andExpect(jsonPath("$.schedule.lastDay").value(true));

        String update = """
            {"name":"Контроль","version":0,"schedule":{"frequency":"custom","dates":["2026-11-21","2026-11-20"]}}
            """;
        mvc.perform(put(url).requestAttr(REQUEST_ATTRIBUTE, access).contentType("application/json").content(update))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.journal.version").value(1))
            .andExpect(jsonPath("$.startDate").value("2026-11-19"))
            .andExpect(jsonPath("$.schedule.dates[0]").value("2026-11-20"));
        mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.schedule.dates[1]").value("2026-11-21"));
        mvc.perform(put(url).requestAttr(REQUEST_ATTRIBUTE, access).contentType("application/json").content(update))
            .andExpect(status().isConflict());
        mvc.perform(put(url).requestAttr(REQUEST_ATTRIBUTE, access).contentType("application/json").content(
                update.replace("\"version\":0", "\"version\":1")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.journal.version").value(1));
        mvc.perform(put(url).requestAttr(REQUEST_ATTRIBUTE, access).contentType("application/json").content("""
                {"name":"Попытка","version":1,"startDate":"2026-11-22"}
                """))
            .andExpect(status().is(422));
        mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.journal.name").value("Контроль"))
            .andExpect(jsonPath("$.journal.version").value(1))
            .andExpect(jsonPath("$.startDate").value("2026-11-19"));
        assertEquals("custom", sql.queryForObject("""
            select after_data->'schedule'->>'frequency' from audit_event
            where journal_id=? and before_data->'schedule'->>'frequency'='monthly'
            """, String.class, id));

        mvc.perform(put(url).requestAttr(REQUEST_ATTRIBUTE, access).contentType("application/json").content("""
                {"name":"Контроль","version":1,"schedule":{"frequency":"none"}}
                """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.journal.version").value(2))
            .andExpect(jsonPath("$.startDate").value("2026-11-19"))
            .andExpect(jsonPath("$.schedule.frequency").value("none"));
    }

    @Test
    void rejectsInvalidSchedulesBeforeCreatingJournal() throws Exception {
        var fixture = seed(107);
        var access = fixture.access(Role.MANAGER, 1L);
        for (String schedule : List.of(
            """
            {"frequency":"weekly","interval":1,"weekdays":[0]}
            """,
            """
            {"frequency":"monthly","interval":2,"monthDays":[]}
            """,
            """
            {"frequency":"daily","interval":1,"endDate":"2026-11-18"}
            """,
            """
            {"frequency":"once","times":["24:00"]}
            """
        )) {
            mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, access)
                    .contentType("application/json").content("""
                        {"name":"Контроль","templateId":"%s","templateVersion":0,"locationId":1,
                         "startDate":"2026-11-19","schedule":%s}
                        """.formatted(fixture.template(), schedule)))
                .andExpect(status().is(422));
        }
        mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, access)
                .contentType("application/json").content("""
                    {"name":"Контроль","templateId":"%s","templateVersion":0,"locationId":1,
                     "startDate":"2026-11-19","schedule":{"frequency":"daily","interval":1.5}}
                    """.formatted(fixture.template())))
            .andExpect(status().isBadRequest());
        assertEquals(0, sql.queryForObject("select count(*) from journal where organization_id=?",
            Integer.class, fixture.organization()));
        assertEquals(0, sql.queryForObject("select count(*) from audit_event where organization_id=?",
            Integer.class, fixture.organization()));
    }

    @Test
    void rejectsInvalidCreateWithoutLeavingPartialState() throws Exception {
        var fixture = seed(105);
        var access = fixture.access(Role.MANAGER, 1L);
        mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, access)
                .contentType("application/json").content(createBody(fixture, 1, 1)))
            .andExpect(status().isConflict())
            .andExpect(header().string("Content-Type", "application/problem+json"))
            .andExpect(jsonPath("$.detail").isString());
        mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, access)
                .contentType("application/json").content(createBody(fixture, 1, 0).replace("Контроль", " ")))
            .andExpect(status().is(422));
        var unknownActor = new JournalAccess(fixture.organization(), UUID.randomUUID(), Role.MANAGER, Set.of(1L));
        mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, unknownActor)
                .contentType("application/json").content(createBody(fixture, 1, 0)))
            .andExpect(status().isConflict());
        assertEquals(0, sql.queryForObject("select count(*) from journal where organization_id=?",
            Integer.class, fixture.organization()));
        assertEquals(0, sql.queryForObject("select count(*) from journal_field where organization_id=?",
            Integer.class, fixture.organization()));
    }

    @Test
    void simultaneousCreatesWithTheSameNameCommitOnlyOnce() throws Exception {
        var fixture = seed(4905);
        var access = fixture.access(Role.MANAGER, 1L);
        var start = new java.util.concurrent.CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Integer> create = () -> {
                start.await(5, TimeUnit.SECONDS);
                return mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, access).contentType("application/json")
                    .content(createBody(fixture, 1, 0))).andReturn().getResponse().getStatus();
            };
            var first = executor.submit(create);
            var second = executor.submit(create);
            assertEquals(Set.of(201, 409), Set.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)));
        }
        assertEquals(1, sql.queryForObject("select count(*) from journal where organization_id=4905", Integer.class));
        assertEquals(1, sql.queryForObject("select count(*) from audit_event where organization_id=4905", Integer.class));
    }

    @Test
    void draftsPreserveSchemaAndFollowVersionedLifecycle() throws Exception {
        var fixture = seed(4901);
        var access = fixture.access(Role.MANAGER, 1L, 2L);
        var draft = createDraft(fixture, access);
        String url = API + "/" + journalId(draft);
        var snapshot = json.readTree(draft.getResponse().getContentAsByteArray()).get("columns");
        mvc.perform(get(API).param("status", "draft").requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.items.length()").value(1));
        mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.journal.status").value("draft"))
            .andExpect(jsonPath("$.schedule.frequency").value("weekly"))
            .andExpect(jsonPath("$.schedule.weekdays[0]").value(1));
        for (var denied : List.of(fixture.access(Role.EMPLOYEE, 1L), fixture.access(Role.MANAGER),
                new JournalAccess(4901, UUID.randomUUID(), Role.MANAGER, Set.of(1L)))) {
            mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, denied)).andExpect(status().isNotFound());
            mvc.perform(get(API).requestAttr(REQUEST_ATTRIBUTE, denied)).andExpect(jsonPath("$.items").isEmpty());
        }
        assertThrows(DataIntegrityViolationException.class, () -> insertPendingEntry(fixture, journalId(draft)));
        transition(access, url, "activate", 0).andExpect(status().is(422));
        transition(access, url, "complete", 0).andExpect(status().isConflict());
        var assignment = assignment(fixture);
        edit(access, url, assignment).andExpect(status().isOk())
            .andExpect(jsonPath("$.journal.version").value(1))
            .andExpect(jsonPath("$.journal.locationId").value(1))
            .andExpect(jsonPath("$.journal.responsibleUid").value(fixture.member().toString()));
        edit(access, url, assignment).andExpect(status().isConflict());
        transition(access, url, "activate", 0).andExpect(status().isConflict());
        transition(access, url, "activate", 1).andExpect(status().is(422));
        setLegalEntity(fixture);
        var active = transition(access, url, "activate", 1).andExpect(status().isOk())
            .andExpect(jsonPath("$.journal.status").value("active"))
            .andExpect(jsonPath("$.journal.version").value(2))
            .andExpect(jsonPath("$.schedule.frequency").value("daily")).andReturn();
        assertEquals(snapshot, json.readTree(active.getResponse().getContentAsByteArray()).get("columns"));
        transition(access, url, "activate", 2).andExpect(status().isConflict());
        edit(access, url, """
            {"version":2,"name":"Смена","locationId":2}
            """).andExpect(status().isConflict());
        transition(access, url, "complete", 1).andExpect(status().isConflict());
        transition(fixture.access(Role.EMPLOYEE, 1L), url, "complete", 2).andExpect(status().isForbidden());
        transition(access, url, "complete", 2).andExpect(status().isOk())
            .andExpect(jsonPath("$.journal.status").value("completed"))
            .andExpect(jsonPath("$.journal.completedAt").isString());
        mvc.perform(get(API).requestAttr(REQUEST_ATTRIBUTE, access)).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get(API).param("status","completed").requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.items[0].version").value(3));
        edit(access, url, updateBody(fixture, 3)).andExpect(status().isConflict());
        mvc.perform(delete(url).param("version","3").requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(status().isNoContent());
        mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.journal.status").value("archived"))
            .andExpect(jsonPath("$.journal.completedAt").isString())
            .andExpect(jsonPath("$.journal.version").value(4));
        assertEquals(List.of("draft_created", "draft_updated", "journal_activated", "journal_completed", "journal_archived"),
            sql.queryForList("""
                select event_type from audit_event where journal_id=? order by (after_data->>'version')::bigint
                """, String.class, journalId(draft)));
    }

    @Test
    void activationRechecksTemplateNameAndCurrentAssignments() throws Exception {
        var fixture = seed(4902);
        var access = fixture.access(Role.OWNER, 1L, 2L);
        var url = API + "/" + journalId(createDraft(fixture, access));
        setLegalEntity(fixture);
        edit(access, url, assignment(fixture).replace("\"locationId\":1", "\"locationId\":2"))
            .andExpect(status().is(422));
        edit(access, url, assignment(fixture)).andExpect(status().isOk());
        transition(fixture.access(Role.OWNER, 2L), url, "activate", 1).andExpect(status().isNotFound());
        sql.update("delete from directory_active_member_location where organization_id=4902");
        transition(access, url, "activate", 1).andExpect(status().is(422));
        sql.update("insert into directory_active_member_location values(4902,?,1)", fixture.member());
        var other = insertJournal(fixture, 2, UUID.randomUUID().toString());
        sql.update("update journal set name=' смена ' where id=?", other);
        transition(access, url, "activate", 1).andExpect(status().isConflict());
        sql.update("update journal set name='Другой' where id=?", other);
        sql.update("update template set version=version+1 where organization_id=4902");
        transition(access, url, "activate", 1).andExpect(status().isConflict());
        mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.journal.status").value("draft"))
            .andExpect(jsonPath("$.journal.version").value(1));
    }

    @Test
    void discardsOnlyUnassignedDraftsAndKeepsAudit() throws Exception {
        var fixture = seed(4903);
        var access = fixture.access(Role.MANAGER, 1L);
        var url = API + "/" + journalId(createDraft(fixture, access));
        edit(access, url, assignment(fixture)).andExpect(status().isOk());
        mvc.perform(delete(url).param("version","1").requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(status().isConflict());
        edit(access, url, """
            {"name":"Смена","version":1,"locationId":null,"responsibleUid":null}
            """).andExpect(status().isOk()).andExpect(jsonPath("$.journal.version").value(2));
        mvc.perform(delete(url).param("version","1").requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(status().isConflict());
        mvc.perform(delete(url).param("version","2").requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(status().isNoContent());
        mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access)).andExpect(status().isNotFound());
        mvc.perform(get(API).param("includeArchived","true").requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.items").isEmpty());
        assertEquals(1, sql.queryForObject("""
            select count(*) from audit_event where organization_id=4903 and event_type='draft_deleted'
            """, Integer.class));
    }

    @Test
    void rejectsUnsupportedStatusWrongBranchAndStaleResponsible() throws Exception {
        var fixture = seed(4904);
        var access = fixture.access(Role.MANAGER, 1L, 2L);
        var body = createBody(fixture, 2, 0);
        for (var extra : List.of("\"status\":\"completed\"", "\"responsibleUid\":\"" + fixture.member() + "\"")) {
            mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, access).contentType("application/json")
                .content(body.replace("}", "," + extra + "}"))).andExpect(status().is(422));
        }
        var url = API + "/" + journalId(mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, access)
            .contentType("application/json").content(createBody(fixture, 1, 0))).andExpect(status().isCreated()).andReturn());
        edit(access, url, updateBody(fixture, 0)).andExpect(status().isOk());
        sql.update("update directory_member set status='suspended' where organization_id=4904");
        edit(access, url, updateBody(fixture, 1)).andExpect(status().is(422));
        edit(access, url, """
            {"name":"Смена","version":1,"status":"draft"}
            """).andExpect(status().isBadRequest());
        sql.update("update directory_location set is_removed=true where organization_id=4904");
        edit(access, url, """
            {"name":"Смена","version":1}
            """).andExpect(status().is(422));
    }

    private MvcResult createDraft(Fixture fixture, JournalAccess access) throws Exception {
        return mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, access).contentType("application/json").content("""
            {"name":"Смена","status":"draft","templateId":"%s","templateVersion":0,
             "schedule":{"frequency":"weekly","weekdays":[5,1],"interval":1}}
            """.formatted(fixture.template()))).andExpect(status().isCreated()).andReturn();
    }

    private void setLegalEntity(Fixture fixture) {
        sql.update("""
            update directory_location set source_payload='{"legal_entity":{"name":"Организация"}}'
            where organization_id=? and location_id=1
            """, fixture.organization());
    }

    private String assignment(Fixture fixture) {
        return """
            {"name":"Смена","locationId":1,"version":0,"responsibleUid":"%s","startDate":"2026-12-01",
             "schedule":{"frequency":"daily","interval":2}}
            """.formatted(fixture.member());
    }

    private ResultActions edit(JournalAccess access, String url, String data) throws Exception {
        return mvc.perform(put(url).requestAttr(REQUEST_ATTRIBUTE, access).contentType("application/json").content(data));
    }

    private ResultActions transition(JournalAccess access, String url, String action, int version) throws Exception {
        return mvc.perform(post(url + "/" + action).requestAttr(REQUEST_ATTRIBUTE, access)
            .contentType("application/json").content("{\"version\":" + version + "}"));
    }

    private UUID journalId(MvcResult result) throws Exception {
        var body = json.readTree(result.getResponse().getContentAsByteArray());
        return UUID.fromString(body.path("journal").path("id").asString());
    }

    private static String createBody(Fixture fixture, long location, long version) {
        return """
            {"name":" Контроль ","templateId":"%s","templateVersion":%d,"locationId":%d}
            """.formatted(fixture.template(), version, location);
    }

    private static String updateBody(Fixture fixture, long version) {
        return """
            {"name":"Переименован","responsibleUid":"%s","version":%d}
            """.formatted(fixture.member(), version);
    }

    private Fixture seed(long organization) {
        UUID member = UUID.randomUUID();
        UUID template = UUID.randomUUID();
        UUID confirmationField = UUID.randomUUID();
        transactions.executeWithoutResult(tx -> {
            sql.update("insert into organization(id, issuer) values (?,'test')", organization);
            sql.update("""
                insert into directory_member (organization_id, member_uid, full_name, status)
                values (?, ?, 'Тестовый сотрудник', 'active')
                """, organization, member);
            sql.update("""
                insert into directory_location (organization_id, location_id, status) values (?, 1, 'active'), (?, 2, 'active')
                """, organization, organization);
            sql.update("""
                insert into directory_active_member_location(organization_id,member_uid,location_id) values (?,?,1)
                """, organization, member);
            sql.update("""
                insert into template (organization_id, id, name, status, created_by_uid)
                values (?, ?, 'Шаблон', 'active', ?)
                """, organization, template, member);
            sql.update("""
                insert into template_field (organization_id, id, template_id, position, type, name, required)
                values (?, gen_random_uuid(), ?, 0, 'text', 'Комментарий', false)
                """, organization, template);
            sql.update("""
                insert into template_field (organization_id, id, template_id, position, type, name, required,
                    confirmation_rule, confirmation_timing)
                values (?, ?, ?, 1, 'confirmation', 'Подпись', true, 'selected_members', 'deferred')
                """, organization, confirmationField, template);
            sql.update("""
                insert into template_field_approver (organization_id, field_id, member_uid) values (?, ?, ?)
                """, organization, confirmationField, member);
        });
        return new Fixture(organization, member, template);
    }

    private UUID insertJournal(Fixture fixture, long location, String id) {
        UUID journal = UUID.fromString(id);
        sql.update("""
            insert into journal (organization_id, id, template_id, template_version, name, location_id, status,
                created_by_uid, created_at)
            values (?, ?, ?, 0, 'Журнал', ?, 'active', ?, '2026-01-01T00:00:00Z')
            """, fixture.organization(), journal, fixture.template(), location, fixture.member());
        return journal;
    }

    private UUID insertPendingEntry(Fixture fixture, UUID journal) {
        var entry = UUID.randomUUID();
        transactions.executeWithoutResult(tx -> {
            sql.update("insert into journal_entry (organization_id, id, journal_id, author_uid) values (?, ?, ?, ?)",
                fixture.organization(), entry, journal, fixture.member());
            sql.update("""
                insert into entry_cell (organization_id, journal_id, entry_id, field_id, field_type, state)
                select organization_id, journal_id, ?, id, type,
                    case when type = 'confirmation' then 'pending' else 'skipped' end
                from journal_field where organization_id=? and journal_id=?
                """, entry, fixture.organization(), journal);
        });
        return entry;
    }

    private void confirmEntry(Fixture fixture, UUID entry) {
        transactions.executeWithoutResult(tx -> {
            sql.update("""
                insert into cell_confirmation
                    (organization_id, journal_id, entry_id, field_id, confirmer_uid, full_name_snapshot, role_snapshot)
                select organization_id, journal_id, entry_id, field_id, ?, 'Тестовый сотрудник', 'manager'
                from entry_cell where organization_id=? and entry_id=? and field_type='confirmation'
                """, fixture.member(), fixture.organization(), entry);
            sql.update("""
                update entry_cell set state='filled' where organization_id=? and entry_id=? and field_type='confirmation'
                """, fixture.organization(), entry);
        });
    }

    private void waitForBlockedRequest(int writerPid) {
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        do {
            if (Boolean.TRUE.equals(sql.queryForObject("""
                select exists (
                    select from pg_locks where not granted and ? = any(pg_blocking_pids(pid))
                )
                """, Boolean.class, writerPid))) {
                return;
            }
            LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
        } while (System.nanoTime() < deadline);
        fail("Request did not wait for the journal lock");
    }

    private record Fixture(long organization, UUID member, UUID template) {
        JournalAccess access(Role role, Long... locations) {
            return new JournalAccess(organization, member, role, Set.of(locations));
        }
    }
}
