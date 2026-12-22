package ru.clearbarn.logbuilder.directory;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.test.web.servlet.MockMvc;
import ru.clearbarn.logbuilder.access.JournalAccess;
import java.util.Set;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
import static ru.clearbarn.logbuilder.directory.DirectoryClientTests.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"clearbarn.oidc.enabled=false", "clearbarn.directory.enabled=false",
    "clearbarn.directory.local-preview.enabled=false"})
@AutoConfigureMockMvc
@Import(DirectorySyncTests.Database.class)
class DirectorySyncTests {
    @TestConfiguration
    static class Database {
        @Bean(destroyMethod = "close")
        EmbeddedPostgres postgres() throws java.io.IOException { return EmbeddedPostgres.start(); }

        @Bean
        javax.sql.DataSource dataSource(EmbeddedPostgres postgres) { return postgres.getPostgresDatabase(); }
    }

    @Autowired EmbeddedPostgres postgres;
    @Autowired JdbcTemplate sql;
    @Autowired TransactionTemplate transactions;
    @Autowired MockMvc mvc;
    private static long nextTenant = 1000;
    private final UUID member = UUID.randomUUID();
    private long tenant;
    private MockRestServiceServer server;
    private DirectorySyncService service;

    @BeforeEach
    void setup() {
        tenant = ++nextTenant;
        var properties = properties(tenant);
        var json = JsonMapper.builder().build();
        var builder = RestClient.builder().baseUrl(ORIGIN);
        server = MockRestServiceServer.bindTo(builder).build();
        var client = new DirectoryClient(properties, json, builder.build());
        service = new DirectorySyncService(client, new DirectoryStore(sql, json, properties), transactions, 1000);
    }

    private static String location(long id, String status) {
        return """
            {"id":%d,"name":"Филиал %d","address":null,"status":"%s","updated_at":"2026-11-28T10:00:00Z",
             "legal_entity":{"type":"company","name":"Тест","inn":null,"kpp":null,"ogrn":null,"ogrnip":null}}
            """.formatted(id, id, status);
    }

    private String member(String status, long location) {
        return """
            {"member_uid":"%s","full_name":"Тестовый сотрудник","role":"employee","status":"%s",
             "updated_at":"2026-11-28T10:00:00Z","primary_location":{"id":%d,"name":"Филиал"},
             "locations":[{"id":%d,"name":"Филиал"}],"primary_position":{"id":7,"name":"Должность"},
             "positions":[{"id":7,"name":"Должность"}],"location_scope":"assigned_locations"}
            """.formatted(member, status, location, location);
    }

    private void expectToken() {
        server.expect(requestTo(API + "/auth/token"))
            .andRespond(withSuccess(token("access"), MediaType.APPLICATION_JSON));
    }

    private void expectSnapshot(String resource, String rows, String cursor) {
        server.expect(requestTo(org.hamcrest.Matchers.startsWith(API + "/directory/" + resource + "?")))
            .andExpect(queryParam("include_inactive", "true"))
            .andRespond(withSuccess(snapshot(rows, cursor), MediaType.APPLICATION_JSON));
    }

    private void expectChanges(String cursor, String data, String next, boolean hasMore) {
        server.expect(requestTo(API + "/directory/changes?cursor=" + cursor))
            .andRespond(withSuccess("{\"data\":" + data + ",\"next_cursor\":\"" + next
                + "\",\"has_more\":" + hasMore + "}", MediaType.APPLICATION_JSON));
    }

    private String event(long sequence, String operation, String data) {
        return """
            {"sequence":%d,"entity_type":"member","entity_uid":"%s","operation":"%s",
             "occurred_at":"2026-11-28T10:00:00Z","reason":"terminated","data":%s}
            """.formatted(sequence, member, operation, data);
    }

    private void expectAssignments(String rows) {
        server.expect(requestTo(org.hamcrest.Matchers.startsWith(API + "/directory/members?")))
            .andExpect(queryParam("include_inactive", "false"))
            .andRespond(withSuccess(snapshot(rows, "active-1"), MediaType.APPLICATION_JSON));
    }

    private void seed() {
        expectToken();
        expectSnapshot("locations", "[" + location(1, "active") + "]", "locations-1");
        expectSnapshot("members", "[" + member("active", 1) + "]", "members-1");
        expectAssignments("[" + member("active", 1) + "]");
        assertTrue(service.synchronize());
        server.verify();
        server.reset();
    }

    @Test
    void servesTheSyncedCatalogOnlyWithinTheVerifiedOwnerOrganization() throws Exception {
        seed();
        var access = new JournalAccess(tenant, member, JournalAccess.Role.OWNER, Set.of(1L));
        mvc.perform(get("/api/v1/directory").requestAttr(JournalAccess.REQUEST_ATTRIBUTE, access))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.employees[0].member_uid").value(member.toString()))
            .andExpect(jsonPath("$.locations[0].id").value(1))
            .andExpect(jsonPath("$.syncedAt").isNotEmpty());
        mvc.perform(get("/api/v1/directory")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/directory").header("Authorization", "Bearer TEST-PREVIEW-TOKEN"))
            .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/directory").requestAttr(JournalAccess.REQUEST_ATTRIBUTE,
                new JournalAccess(tenant, member, JournalAccess.Role.MANAGER, Set.of(1L))))
            .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/directory").requestAttr(JournalAccess.REQUEST_ATTRIBUTE,
                new JournalAccess(tenant + 10000, member, JournalAccess.Role.OWNER, Set.of(1L))))
            .andExpect(status().isServiceUnavailable());
    }

    @Test
    void optionsUseOnlyCurrentLinksAndNeverExposeFullDirectoryData() throws Exception {
        seed();
        var path = "/api/v1/directory/options";
        var access = new JournalAccess(tenant, member, JournalAccess.Role.EMPLOYEE, Set.of(1L));
        sql.update("insert into directory_location(organization_id,location_id,status) values (?,2,'active')", tenant);
        sql.update("insert into directory_member_location values (?,?,2)", tenant, member);
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).requestAttr(JournalAccess.REQUEST_ATTRIBUTE, access))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.locations.length()").value(1))
            .andExpect(jsonPath("$.locations[0].legalEntityName").value("Тест"))
            .andExpect(jsonPath("$.locations[0].legal_entity").doesNotExist())
            .andExpect(jsonPath("$.employees[0].memberUid").value(member.toString()))
            .andExpect(jsonPath("$.employees[0].positions").doesNotExist())
            .andExpect(jsonPath("$.employees[0].locations").doesNotExist());
        mvc.perform(get(path).param("locationId","2").requestAttr(JournalAccess.REQUEST_ATTRIBUTE, access))
            .andExpect(status().isForbidden());
        var manager = new JournalAccess(tenant, member, JournalAccess.Role.MANAGER, Set.of(1L, 2L));
        mvc.perform(get(path).param("locationId","2").requestAttr(JournalAccess.REQUEST_ATTRIBUTE, manager))
            .andExpect(status().isOk()).andExpect(jsonPath("$.employees").isEmpty());
        for (var denied : java.util.List.of(new JournalAccess(tenant, member, JournalAccess.Role.OWNER, Set.of()),
                new JournalAccess(tenant + 10000, member, JournalAccess.Role.OWNER, Set.of(1L)))) {
            mvc.perform(get(path).requestAttr(JournalAccess.REQUEST_ATTRIBUTE, denied))
                .andExpect(jsonPath("$.locations").isEmpty()).andExpect(jsonPath("$.employees").isEmpty());
        }
        expectChanges("locations-1", "[]", "locations-2", false);
        expectChanges("members-1", "[]", "members-2", false);
        expectChanges("active-1", "[" + event(11, "upsert", member("active", 2)) + "]", "active-2", false);
        assertTrue(service.synchronize());
        mvc.perform(get(path).requestAttr(JournalAccess.REQUEST_ATTRIBUTE, access))
            .andExpect(jsonPath("$.employees").isEmpty());
        mvc.perform(get(path).param("locationId","2").requestAttr(JournalAccess.REQUEST_ATTRIBUTE, manager))
            .andExpect(jsonPath("$.employees[0].memberUid").value(member.toString()));
        sql.update("update directory_location set is_removed=true where organization_id=? and location_id=2", tenant);
        mvc.perform(get(path).requestAttr(JournalAccess.REQUEST_ATTRIBUTE, manager))
            .andExpect(jsonPath("$.employees").isEmpty()).andExpect(jsonPath("$.locations.length()").value(1));
        server.verify();
    }

    private String checkpoint(String resource) {
        return sql.queryForObject("select delta_cursor from directory_sync_checkpoint where organization_id=? and resource=?",
            String.class, tenant, resource);
    }

    @Test
    void snapshotsPreserveFullInactivePayloadAndDoNotTouchAnotherOrganization() {
        long other = 999;
        sql.update("insert into organization(id, issuer) values (?, 'other') on conflict do nothing", other);
        sql.update("insert into directory_location(organization_id,location_id,name) values (?,1,'Other') on conflict do nothing", other);
        expectToken();
        expectSnapshot("locations", "[" + location(1, "archived") + "]", "locations-full");
        expectSnapshot("members", "[" + member("terminated", 1) + "]", "members-full");
        expectAssignments("[]");
        assertTrue(service.synchronize());
        assertEquals("locations-full", checkpoint("locations"));
        assertEquals("members-full", checkpoint("members"));
        assertEquals("terminated", sql.queryForObject("select status from directory_member where organization_id=?", String.class, tenant));
        assertEquals(7, sql.queryForObject("select (source_payload->'primary_position'->>'id')::int from directory_member where organization_id=?",
            Integer.class, tenant));
        assertEquals(1, sql.queryForObject("select count(*) from directory_member_location where organization_id=?", Integer.class, tenant));
        assertEquals("Other", sql.queryForObject("select name from directory_location where organization_id=?", String.class, other));
        server.verify();
    }

    @Test
    void consumesEmptyIntermediateDeltaAndReplaysUpsertsIdempotently() {
        seed();
        for (int replay = 0; replay < 2; replay++) {
            expectChanges("locations-1", "[]", "locations-1", false);
            expectChanges(replay == 0 ? "members-1" : "members-3", "[]", "members-2", true);
            expectChanges("members-2", "[" + event(10, "upsert", member("terminated", 1)) + "]", "members-3", false);
            expectChanges("active-1", "[" + event(10, "remove", "null") + "]", "active-1", false);
            assertTrue(service.synchronize());
            assertEquals("members-3", checkpoint("members"));
            assertEquals(1, sql.queryForObject("select count(*) from directory_member where organization_id=?", Integer.class, tenant));
            assertEquals(1, sql.queryForObject("select count(*) from directory_member_location where organization_id=?", Integer.class, tenant));
            assertEquals("terminated", sql.queryForObject("select status from directory_member where organization_id=?", String.class, tenant));
            server.verify();
            server.reset();
        }
    }

    @Test
    void repeatedRemovalsKeepHistoricalReferencesAndClearAssignments() {
        seed();
        var template = UUID.randomUUID();
        transactions.executeWithoutResult(tx -> {
            sql.update("""
                insert into template(organization_id,id,name,status,created_by_uid)
                values (?,?,'History','active',?)
                """, tenant, template, member);
            sql.update("""
                insert into template_field(organization_id,id,template_id,position,type,name,required)
                values (?,gen_random_uuid(),?,0,'text','Note',false)
                """, tenant, template);
        });
        for (int replay = 0; replay < 2; replay++) {
            expectChanges("locations-1", "[]", "locations-1", false);
            expectChanges(replay == 0 ? "members-1" : "members-removed",
                "[" + event(10, "remove", "null") + "]", "members-removed", false);
            expectChanges("active-1", "[" + event(10, "remove", "null") + "]", "active-1", false);
            assertTrue(service.synchronize());
            assertTrue(sql.queryForObject("select is_removed from directory_member where organization_id=?", Boolean.class, tenant));
            assertEquals(0, sql.queryForObject("select count(*) from directory_member_location where organization_id=?", Integer.class, tenant));
            assertEquals(1, sql.queryForObject("select count(*) from template where organization_id=?", Integer.class, tenant));
            server.verify();
            server.reset();
        }
    }

    @Test
    void replacesOnlyExpiredResourceAndMarksMissingRowsInsteadOfDeletingHistory() {
        seed();
        expectChanges("locations-1", "[]", "locations-2", false);
        server.expect(requestTo(API + "/directory/changes?cursor=members-1"))
            .andRespond(withStatus(HttpStatus.GONE));
        expectSnapshot("members", "[]", "members-new-snapshot");
        expectChanges("active-1", "[]", "active-2", false);
        assertTrue(service.synchronize());
        assertEquals("locations-2", checkpoint("locations"));
        assertEquals("members-new-snapshot", checkpoint("members"));
        assertTrue(sql.queryForObject("select is_removed from directory_member where organization_id=?", Boolean.class, tenant));
        server.verify();
    }

    @Test
    void failedSnapshotPageRollsBackBothStreamsAndCheckpoints() {
        seed();
        expectChanges("locations-1", "[]", "locations-2", false);
        server.expect(requestTo(API + "/directory/changes?cursor=members-1"))
            .andRespond(withStatus(HttpStatus.GONE));
        server.expect(requestTo(org.hamcrest.Matchers.startsWith(API + "/directory/members?")))
            .andRespond(withSuccess("""
                {"data":[],"page":{"has_more":true,"next_cursor":"page-2"},"delta_cursor":"new-delta"}
                """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(API + "/directory/members?page_cursor=page-2"))
            .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        assertThrows(DirectoryException.class, service::synchronize);
        assertEquals("locations-1", checkpoint("locations"));
        assertEquals("members-1", checkpoint("members"));
        assertFalse(sql.queryForObject("select is_removed from directory_member where organization_id=?", Boolean.class, tenant));
        assertEquals(1, sql.queryForObject("select count(*) from directory_member_location where organization_id=?", Integer.class, tenant));
        server.verify();
    }

    @Test
    void malformedDeltaRollsBackAlreadyAppliedRowsAndCursor() {
        seed();
        expectChanges("locations-1", "[]", "locations-2", false);
        expectChanges("members-1", "[" + event(5, "upsert", member("terminated", 1)) + ","
            + event(6, "unknown-operation", "null") + "]", "members-broken", false);
        assertThrows(DirectoryException.class, service::synchronize);
        assertEquals("locations-1", checkpoint("locations"));
        assertEquals("members-1", checkpoint("members"));
        assertEquals("active", sql.queryForObject("select status from directory_member where organization_id=?", String.class, tenant));
        server.verify();
    }

    @Test
    void resolvesLocationCreatedBetweenIndependentSnapshots() {
        expectToken();
        expectSnapshot("locations", "[]", "locations-1");
        expectSnapshot("members", "[" + member("active", 2) + "]", "members-1");
        server.expect(requestTo(API + "/directory/locations/2?include_inactive=true"))
            .andRespond(withSuccess("{\"data\":" + location(2, "active") + "}", MediaType.APPLICATION_JSON));
        expectAssignments("[" + member("active", 2) + "]");
        assertTrue(service.synchronize());
        assertEquals(2L, sql.queryForObject("select primary_location_id from directory_member where organization_id=?", Long.class, tenant));
        server.verify();
    }

    @Test
    void refusesExistingOrganizationWithDifferentIssuerBeforeCallingApi() {
        sql.update("insert into organization(id,issuer) values (?,'other-issuer')", tenant);
        assertThrows(DirectoryException.class, service::synchronize);
        server.verify();
    }

    @Test
    void skipsSynchronizationWhenAnotherInstanceHoldsTheTenantLock() throws Exception {
        try (var connection = postgres.getPostgresDatabase().getConnection()) {
            connection.setAutoCommit(false);
            try (var statement = connection.prepareStatement("select pg_advisory_xact_lock(?,?)")) {
                statement.setInt(1, 0x43424c44);
                statement.setInt(2, Long.hashCode(tenant));
                statement.execute();
            }
            assertFalse(service.synchronize());
            connection.rollback();
        }
        server.verify();
    }
}
