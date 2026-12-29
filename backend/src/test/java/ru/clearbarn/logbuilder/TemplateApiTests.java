package ru.clearbarn.logbuilder;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import ru.clearbarn.logbuilder.access.JournalAccess;
import ru.clearbarn.logbuilder.access.JournalAccess.Role;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static ru.clearbarn.logbuilder.access.JournalAccess.REQUEST_ATTRIBUTE;

@SpringBootTest(properties = {"clearbarn.oidc.enabled=false", "clearbarn.directory.enabled=false",
    "clearbarn.directory.local-preview.enabled=false"})
@AutoConfigureMockMvc
@Import(LogBuilderApplicationTests.Database.class)
class TemplateApiTests {
    private static final String API = "/api/v1/templates";
    private static final String TEXT = """
        {"name":"Комментарий","type":"text","required":false}
        """;
    private static final String SIMPLE = """
        {"name":"Контроль","columns":[%s]}
        """.formatted(TEXT);

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate sql;
    @Autowired ObjectMapper json;

    @Test
    void publishesTemplateOperations() throws Exception {
        mvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.paths['/api/v1/templates'].get").exists())
            .andExpect(jsonPath("$.paths['/api/v1/templates'].post.responses['201']").exists())
            .andExpect(jsonPath("$.paths['/api/v1/templates/{id}'].get").exists())
            .andExpect(jsonPath("$.paths['/api/v1/templates/{id}'].put").exists())
            .andExpect(jsonPath("$.paths['/api/v1/templates/{id}'].delete.responses['204']").exists());
    }

    @Test
    void onlyOneConcurrentEditCanAdvanceTheTemplateVersionAndItsHistory() throws Exception {
        var manager = seed(5901);
        var original = body(create(manager, SIMPLE).andExpect(status().isCreated()));
        var id = original.at("/template/id").asString();
        var url = API + "/" + id;
        var edit = """
            {"name":"Контроль","version":0,"columns":[{"id":"%s","type":"text","name":"%%s","required":false}]}
            """.formatted(original.at("/columns/0/id").asString());
        assertEquals(List.of(200, 409), ConcurrentRequests.statuses(
            () -> update(manager, url, edit.formatted("Первое")),
            () -> update(manager, url, edit.formatted("Второе"))));
        var saved = body(read(manager, url).andExpect(status().isOk()));
        assertEquals(1, saved.at("/template/version").asInt());
        assertEquals(saved.at("/columns/0/name").asString(), sql.queryForObject("""
            select after_data->'columns'->0->>'name' from audit_event where template_id=?::uuid
              and event_type='template_updated' and before_data->>'version'='0' and after_data->>'version'='1'
              and actor_uid=? and actor_role_snapshot='manager' and actor_name_snapshot='Тестовый сотрудник'
            """, String.class, id, manager.memberUid()));
        archive(manager, url, 0).andExpect(status().isConflict());
        archive(manager, url, 1).andExpect(status().isNoContent());
        assertThrows(DataIntegrityViolationException.class, () -> sql.update(
            "update template_field set name='changed' where template_id=?::uuid", id));
        assertThrows(DataIntegrityViolationException.class, () -> sql.update(
            "update template set status='active' where id=?::uuid", id));
        assertEquals(3, sql.queryForObject("select count(*) from audit_event where template_id=?::uuid", Integer.class, id));
    }

    @Test
    void removedOrSuspendedEditorCannotMutateTemplatesOrJournals() throws Exception {
        var manager = seed(5902);
        var id = body(create(manager, SIMPLE)).at("/template/id").asString();
        var journalUrl = journal(manager, id, 0).andExpect(status().isCreated()).andReturn().getResponse()
            .getHeader("Location");
        for (boolean removed : List.of(false, true)) {
            sql.update("update directory_member set status=?,is_removed=? where organization_id=?",
                removed ? "active" : "suspended", removed, manager.organizationId());
            create(manager, SIMPLE).andExpect(status().isConflict());
            archive(manager, API + "/" + id, 0).andExpect(status().isConflict());
            archive(manager, journalUrl, 0).andExpect(status().isConflict());
            update(manager, journalUrl, """
                {"name":"Изменено","version":0}
                """).andExpect(status().isConflict());
        }
        read(manager, journalUrl).andExpect(jsonPath("$.journal.version").value(0));
        read(manager, API + "/" + id).andExpect(jsonPath("$.template.version").value(0));
        assertEquals(2, sql.queryForObject(
            "select count(*) from audit_event where organization_id=?", Integer.class, manager.organizationId()));
    }

    @Test
    void changesOnlyFutureJournalsAndArchivesOnce() throws Exception {
        var manager = seed(351);
        var signer = addMember(manager.organizationId(), "active", false);
        var created = create(manager, """
            {"name":" Контроль ","description":"Смена","columns":[
                {"type":"sequence","required":false},
                {"type":"number","name":"Градусы","required":true,"minValue":0,"maxValue":8,"placeholder":"5"},
                {"type":"confirmation","name":"Подпись","required":true,"confirmationRule":"selected_members",
                 "confirmationTiming":"deferred","approverUids":["%s","%s"]}
            ]}
            """.formatted(manager.memberUid(), signer))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.template.version").value(0))
            .andExpect(jsonPath("$.template.name").value("Контроль"))
            .andExpect(jsonPath("$.template.description").value("Смена"))
            .andExpect(jsonPath("$.columns[0].name").value("№"))
            .andExpect(jsonPath("$.columns[1].position").value(1));
        var original = body(created);
        var id = original.at("/template/id").asString();
        var url = API + "/" + id;
        created.andExpect(header().string("Location", url));
        assertEquals(original.get("columns"), body(read(manager, url)).get("columns"));
        var journal = body(journal(manager, id, 0).andExpect(status().isCreated()));
        var journalUrl = "/api/v1/journals/" + journal.at("/journal/id").asString();
        var number = original.at("/columns/1/id").asString();
        var confirmation = original.at("/columns/2/id").asString();
        assertEquals(number, journal.at("/columns/1/sourceFieldId").asString());
        assertEquals(original.at("/columns/2/approverUids"), journal.at("/columns/2/approverUids"));

        var update = """
            {"name":"Контроль","version":0,"description":"Смена","columns":[
                {"id":"%s","position":0,"name":"Подпись","type":"confirmation","required":true,
                 "confirmationRule":"selected_members","confirmationTiming":"on_entry","approverUids":["%s"]},
                {"id":"%s","position":1,"name":"Температура","type":"number","required":false,"minValue":-4.5},
                {"name":"Дата","type":"date","required":true,"fillMode":"current_date"}
            ]}
            """.formatted(confirmation, signer, number);
        var changed = body(update(manager, url, update).andExpect(status().isOk())
            .andExpect(jsonPath("$.template.version").value(1))
            .andExpect(jsonPath("$.columns[0].id").value(confirmation)));
        assertEquals(changed.get("columns"), body(read(manager, url)).get("columns"));
        update(manager, url, update).andExpect(status().isConflict());
        archive(manager, url, 0).andExpect(status().isConflict());
        journal(manager, id, 0).andExpect(status().isConflict());
        journal(manager, id, 1).andExpect(status().isCreated())
            .andExpect(jsonPath("$.journal.templateVersion").value(1))
            .andExpect(jsonPath("$.columns[0].sourceFieldId").value(confirmation))
            .andExpect(jsonPath("$.columns[0].approverUids.length()").value(1))
            .andExpect(jsonPath("$.columns[0].approverUids[0]").value(signer.toString()))
            .andExpect(jsonPath("$.columns[0].confirmationTiming").value("on_entry"))
            .andExpect(jsonPath("$.columns[1].required").value(false))
            .andExpect(jsonPath("$.columns[1].minValue").value(-4.5))
            .andExpect(jsonPath("$.columns[2].fillMode").value("current_date"));

        archive(manager, url, 1).andExpect(status().isNoContent());
        archive(manager, url, 1).andExpect(status().isNoContent());
        assertThrows(DataIntegrityViolationException.class, () -> sql.update(
            "delete from template_field_approver where organization_id=? and field_id=?::uuid",
            manager.organizationId(), confirmation));
        assertThrows(DataIntegrityViolationException.class, () -> sql.update("""
            insert into journal(organization_id,id,template_id,template_version,name,location_id,status,created_by_uid)
            values (?,gen_random_uuid(),?::uuid,2,'Из архива',1,'active',?)
            """, manager.organizationId(), id, manager.memberUid()));
        read(manager, API).andExpect(jsonPath("$.items").isEmpty());
        read(manager, API + "?includeArchived=true").andExpect(jsonPath("$.items[0].id").value(id));
        read(manager, url).andExpect(jsonPath("$.template.status").value("archived"))
            .andExpect(jsonPath("$.template.version").value(2));
        update(manager, url, update.replace("\"version\":0", "\"version\":2")).andExpect(status().isConflict());
        journal(manager, id, 2).andExpect(status().isConflict());
        var old = body(read(manager, journalUrl).andExpect(status().isOk()));
        assertEquals(journal.get("columns"), old.get("columns"));
        assertEquals(0, old.at("/journal/templateVersion").asInt());
        assertEquals(List.of("template_created", "template_updated", "template_archived"), sql.queryForList("""
            select event_type from audit_event where template_id=?::uuid and journal_id is null
            order by (after_data->>'version')::bigint
            """, String.class, id));
        assertEquals("Градусы", sql.queryForObject("""
            select before_data->'columns'->1->>'name' from audit_event
            where template_id=?::uuid and event_type='template_updated'
            """, String.class, id));
    }

    @Test
    void removingATemplateFieldPreservesTheJournalCellAndItsOriginalType() throws Exception {
        var manager = seed(358);
        var template = body(create(manager, SIMPLE).andExpect(status().isCreated()));
        var id = template.at("/template/id").asString();
        var journal = body(journal(manager, id, 0).andExpect(status().isCreated()));
        var journalId = journal.at("/journal/id").asString();
        var fieldId = journal.at("/columns/0/id").asString();
        var entryId = UUID.randomUUID();
        // There is no entry endpoint yet. Insert one complete row under the normal database constraints.
        sql.update("""
            with entry as (
                insert into journal_entry(organization_id, id, journal_id, author_uid)
                values (?, ?, ?::uuid, ?) returning organization_id, journal_id, id
            )
            insert into entry_cell(organization_id, journal_id, entry_id, field_id, field_type, state, text_value)
            select organization_id, journal_id, id, ?::uuid, 'text', 'filled', 'Смена принята' from entry
            """, manager.organizationId(), entryId, journalId, manager.memberUid(), fieldId);

        update(manager, API + "/" + id, """
            {"name":"Контроль","version":0,"columns":[{"type":"number","name":"Показание","required":true}]}
            """).andExpect(status().isOk());
        read(manager, "/api/v1/journals/" + journalId)
            .andExpect(jsonPath("$.columns[0].id").value(fieldId))
            .andExpect(jsonPath("$.columns[0].type").value("text"));
        assertEquals("Смена принята", sql.queryForObject("""
            select text_value from entry_cell where organization_id=? and entry_id=? and field_id=?::uuid
            """, String.class, manager.organizationId(), entryId, fieldId));
    }

    @Test
    void scopesTemplatesByOrganizationAndChecksRolesAndPagination() throws Exception {
        var manager = seed(352);
        var other = seed(353);
        var employee = new JournalAccess(352, manager.memberUid(), Role.EMPLOYEE, Set.of(1L));
        var owner = new JournalAccess(352, manager.memberUid(), Role.OWNER, Set.of(1L));
        var id = body(create(owner, SIMPLE).andExpect(status().isCreated())).at("/template/id").asString();
        var url = API + "/" + id;
        mvc.perform(get(API)).andExpect(status().isUnauthorized());
        read(employee, url).andExpect(status().isOk());
        create(employee, SIMPLE).andExpect(status().isForbidden());
        update(employee, url, SIMPLE).andExpect(status().isForbidden());
        archive(employee, url, 0).andExpect(status().isForbidden());
        read(other, API).andExpect(jsonPath("$.items").isEmpty());
        read(other, url).andExpect(status().isNotFound());
        update(other, url, SIMPLE).andExpect(status().isNotFound());
        archive(other, url, 0).andExpect(status().isNotFound());
        create(manager, SIMPLE.replace("Контроль", "Акт")).andExpect(status().isCreated());
        read(employee, API + "?size=1").andExpect(jsonPath("$.hasNext").value(true))
            .andExpect(jsonPath("$.items[0].name").value("Акт"));
        read(employee, API + "?page=1&size=1").andExpect(jsonPath("$.hasNext").value(false))
            .andExpect(jsonPath("$.items[0].id").value(id));
        read(manager, API + "?size=101").andExpect(status().isBadRequest());
        read(manager, API + "?page=-1").andExpect(status().isBadRequest());
        archive(manager, url, -1).andExpect(status().isUnprocessableContent());
        update(manager, url, SIMPLE).andExpect(status().isUnprocessableContent());
    }

    @Test
    void allowsExistingBooleanFieldsAndRoundTripsAutomaticModesWithoutANewVersion() throws Exception {
        var manager = seed(357);
        var original = body(create(manager, """
            {"name":"Смена","columns":[
                {"type":"text","name":"Контроль","required":false},
                {"type":"employee","name":"Автор","required":true,"fillMode":"author"},
                {"type":"location","name":"Филиал","required":false,"fillMode":"author_primary_location"},
                {"type":"next_entry_date","name":"Далее","required":false},
                {"type":"image","name":"Фото","required":true},
                {"type":"confirmation","name":"Подпись","required":true,"confirmationRule":"manager_or_owner",
                 "confirmationTiming":"deferred"}
            ]}
            """).andExpect(status().isCreated()));
        var url = API + "/" + original.at("/template/id").asString();
        sql.update("update template_field set type='boolean' where organization_id=357 and position=0");
        var columns = body(read(manager, url)).get("columns");
        var edit = """
            {"name":"Смена","version":0,"columns":%s}
            """.formatted(columns);
        update(manager, url, edit).andExpect(status().isOk())
            .andExpect(jsonPath("$.template.version").value(0));
        update(manager, url, edit.replace("Смена", "Проверка")).andExpect(status().isOk())
            .andExpect(jsonPath("$.template.version").value(1))
            .andExpect(jsonPath("$.columns[0].type").value("boolean"));
        assertEquals(columns, body(read(manager, url)).get("columns"));
    }

    @Test
    void rejectsWrongSettingsAndInvalidColumnOrder() throws Exception {
        var manager = seed(354);
        for (var column : List.of(
            "null", "{}", TEXT.replace("text", "unknown"), TEXT.replace("text", "boolean"), TEXT.replace("Комментарий", " "),
            TEXT.replace("false", "null"), TEXT.replace("false", "true,\"position\":1"),
            TEXT.replace("false", "true,\"position\":-1"),
            TEXT.replace("false", "true,\"position\":0") + "," + TEXT.replace("false", "true,\"position\":0"),
            TEXT.replace("false", "true,\"minValue\":0"),
            TEXT.replace("false", "true,\"confirmationRule\":\"anyone\""),
            TEXT.replace("false", "true,\"approverUids\":[\"" + manager.memberUid() + "\"]"),
            """
            {"type":"number","name":"N","required":false,"minValue":2,"maxValue":1}
            """,
            """
            {"type":"date","name":"D","required":true,"fillMode":"author"}
            """,
            """
            {"type":"image","name":"I","required":true,"placeholder":"abc"}
            """,
            """
            {"type":"confirmation","name":"C","required":true,"confirmationRule":"anyone","confirmationTiming":"bad"}
            """,
            """
            {"type":"confirmation","name":"C","required":true,"confirmationRule":"invalid","confirmationTiming":"deferred"}
            """,
            """
            {"type":"confirmation","name":"C","required":true}
            """
        )) {
            create(manager, SIMPLE.replace(TEXT, column)).andExpect(status().isUnprocessableContent());
        }
        create(manager, SIMPLE.replace("Контроль", "  ")).andExpect(status().isUnprocessableContent());
        create(manager, SIMPLE.replace(TEXT, "")).andExpect(status().isUnprocessableContent());
        for (var value : List.of("1", "\"true\"", "false,\"position\":0.5", "false,\"min\":1")) {
            create(manager, SIMPLE.replace("false", value)).andExpect(status().isBadRequest());
        }
        read(manager, API).andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void rejectsInvalidSignersAndForeignFieldIdsWithoutChangingTheTemplate() throws Exception {
        var manager = seed(355);
        var foreign = seed(356);
        var inactive = addMember(355, "inactive", false);
        var removed = addMember(355, "active", true);
        var template = body(create(manager, SIMPLE).andExpect(status().isCreated()));
        var url = API + "/" + template.at("/template/id").asString();
        var foreignField = body(create(manager, SIMPLE)).at("/columns/0/id").asString();
        var uid = "\"" + manager.memberUid() + "\"";
        var update = """
            {"version":0,"name":"Подписи","columns":[
                {"type":"confirmation","name":"Подпись","required":false,"confirmationRule":"selected_members",
                 "confirmationTiming":"deferred","approverUids":[%s]}
            ]}
            """;
        for (var uids : List.of("", "null", uid + "," + uid, "\"" + inactive + "\"", "\"" + removed + "\"",
                "\"" + foreign.memberUid() + "\"", "\"" + UUID.randomUUID() + "\"")) {
            update(manager, url, update.formatted(uids)).andExpect(status().isUnprocessableContent());
        }
        update(manager, url, update.formatted(uid).replace("selected_members", "manager"))
            .andExpect(status().isUnprocessableContent());
        var column = template.at("/columns/0").toString();
        var edit = """
            {"version":0,"name":"Правка","columns":[%s]}
            """;
        update(manager, url, edit.formatted(column + "," + column.replace("\"position\":0", "\"position\":1")))
            .andExpect(status().isUnprocessableContent());
        update(manager, url, edit.formatted(column.replace(template.at("/columns/0/id").asString(), foreignField)))
            .andExpect(status().isUnprocessableContent());
        assertEquals(template.get("columns"), body(read(manager, url)).get("columns"));
        update(manager, url, update.formatted(uid)).andExpect(status().isOk())
            .andExpect(jsonPath("$.template.name").value("Подписи"))
            .andExpect(jsonPath("$.template.version").value(1));
        update(manager, url, edit.formatted(TEXT).replace("\"version\":0", "\"version\":1"))
            .andExpect(status().isOk());
        assertEquals(0, sql.queryForObject("select count(*) from template_field_approver where organization_id=355",
            Integer.class));
    }

    private JournalAccess seed(long organization) {
        sql.update("insert into organization(id, issuer) values (?,'test')", organization);
        sql.update("insert into directory_location(organization_id,location_id,status) values (?,1,'active')", organization);
        return new JournalAccess(organization, addMember(organization, "active", false), Role.MANAGER, Set.of(1L));
    }

    private UUID addMember(long organization, String status, boolean removed) {
        var uid = UUID.randomUUID();
        sql.update("""
            insert into directory_member(organization_id, member_uid, full_name, status, is_removed)
            values (?, ?, 'Тестовый сотрудник', ?, ?)
            """, organization, uid, status, removed);
        return uid;
    }

    private ResultActions create(JournalAccess access, String data) throws Exception {
        return mvc.perform(post(API).requestAttr(REQUEST_ATTRIBUTE, access).contentType("application/json").content(data));
    }

    private ResultActions update(JournalAccess access, String url, String data) throws Exception {
        return mvc.perform(put(url).requestAttr(REQUEST_ATTRIBUTE, access).contentType("application/json").content(data));
    }

    private ResultActions archive(JournalAccess access, String url, long version) throws Exception {
        return mvc.perform(delete(url).requestAttr(REQUEST_ATTRIBUTE, access).param("version", Long.toString(version)));
    }

    private ResultActions read(JournalAccess access, String url) throws Exception {
        return mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access));
    }

    private ResultActions journal(JournalAccess access, String template, int version) throws Exception {
        return mvc.perform(post("/api/v1/journals").requestAttr(REQUEST_ATTRIBUTE, access)
            .contentType("application/json").content("""
                {"name":"Журнал %d","templateId":"%s","templateVersion":%d,"locationId":1}
                """.formatted(version, template, version)));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    @Test
    void versionedSystemLibraryIsReadOnlyAndSeparateFromTenantTemplates() throws Exception {
        var manager = seed(360);
        var employee = new JournalAccess(360, manager.memberUid(), Role.EMPLOYEE, Set.of(1L));
        mvc.perform(get(API + "/system")).andExpect(status().isUnauthorized());
        var editions = body(read(employee, API + "/system").andExpect(status().isOk()));
        var id = editions.get(0).get("id").asString();
        assertTrue(body(read(manager, API)).get("items").isEmpty());
        update(manager, API + "/" + id, "{\"version\":1}").andExpect(status().isNotFound());
        archive(manager, API + "/" + id, 1).andExpect(status().isNotFound());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
            () -> sql.update("update system_template_version set name='x' where id=?::uuid", id));
        String request = """
            {"name":"Системный %d","systemTemplateId":"%s","templateVersion":%d,"locationId":1}
            """;
        var snapshots = new java.util.ArrayList<JsonNode>();
        for (int version : List.of(1,2,1)) {
            var card = body(mvc.perform(post("/api/v1/journals").requestAttr(REQUEST_ATTRIBUTE,manager)
                .contentType("application/json").content(request.formatted(snapshots.size(),id,version)))
                .andExpect(status().isCreated()));
            assertEquals(id, card.at("/journal/systemTemplateId").asString());
            assertEquals(version,card.at("/journal/templateVersion").asInt());
            assertEquals(version + 1,card.get("columns").size());
            snapshots.add(card);
        }
        assertNotEquals(snapshots.get(0).at("/columns/0/id"),snapshots.get(2).at("/columns/0/id"));
        assertTrue(body(read(manager,API)).get("items").isEmpty());
        mvc.perform(post("/api/v1/journals").requestAttr(REQUEST_ATTRIBUTE,employee)
            .contentType("application/json").content(request.formatted(5,id,1))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/journals").requestAttr(REQUEST_ATTRIBUTE,manager)
            .contentType("application/json").content(request.formatted(6,id,99))).andExpect(status().isConflict());
        assertEquals(editions,body(read(employee,API + "/system")));
    }
}
