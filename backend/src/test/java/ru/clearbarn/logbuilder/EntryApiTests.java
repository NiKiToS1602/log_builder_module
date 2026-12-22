package ru.clearbarn.logbuilder;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import ru.clearbarn.logbuilder.access.JournalAccess;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static ru.clearbarn.logbuilder.access.JournalAccess.REQUEST_ATTRIBUTE;

@SpringBootTest(properties = {"clearbarn.oidc.enabled=false", "clearbarn.directory.enabled=false",
    "clearbarn.directory.local-preview.enabled=false"})
@AutoConfigureMockMvc
@Import(LogBuilderApplicationTests.Database.class)
class EntryApiTests {
    private static final AtomicLong TENANTS = new AtomicLong(55000);
    private final long org = TENANTS.incrementAndGet();
    private final UUID author = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private final UUID journal = UUID.randomUUID();
    private final JournalAccess access = new JournalAccess(org, author, JournalAccess.Role.EMPLOYEE, Set.of(1L, 2L));
    private final String url = "/api/v1/journals/" + journal + "/entries";
    private final Map<String, String> fields = new HashMap<>();

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate sql;
    @Autowired ObjectMapper json;
    @Autowired TransactionTemplate transactions;

    @BeforeEach
    void prepare() {
        transactions.executeWithoutResult(tx -> seed());
    }

    private void seed() {
        var template = UUID.randomUUID();
        sql.update("insert into organization(id, issuer) values (?, 'test')", org);
        sql.update("""
            insert into directory_location(organization_id, location_id, status)
            values (?,1,'active'), (?,2,'active'), (?,3,'active')
            """, org, org, org);
        sql.update("""
            insert into directory_member(organization_id, member_uid, status, full_name, primary_location_id)
            values (?,?,'active','Автор',2), (?,?,'active','Коллега',1)
            """, org, author, org, other);
        sql.update("insert into directory_active_member_location values (?,?,1),(?,?,1)", org, author, org, other);
        sql.update("insert into template(organization_id,id,name,status,created_by_uid) values (?,?,'T','active',?)",
            org, template, author);
        sql.update("""
            insert into template_field(organization_id,id,template_id,position,type,name,required,fill_mode,
                min_value,max_value,confirmation_rule,confirmation_timing)
            select ?,gen_random_uuid(),?,* from (values
                (0,'sequence','№',true,'manual',null,null,null,null),
                (1,'text','text',true,'manual',null,null,null,null),
                (2,'number','num',false,'manual',0,8,null,null),
                (3,'employee','author',true,'author',null,null,null,null),
                (4,'location','primary',true,'author_primary_location',null,null,null,null),
                (5,'date','today',true,'current_date',null,null,null,null),
                (6,'next_entry_date','next',false,'manual',null,null,null,null),
                (7,'boolean','flag',false,'manual',null,null,null,null),
                (8,'employee','staff',false,'manual',null,null,null,null),
                (9,'location','branch',false,'manual',null,null,null,null),
                (10,'confirmation','later',true,'manual',null,null,'anyone_except_author','deferred'),
                (11,'confirmation','now',true,'manual',null,null,'author','on_entry'),
                (12,'image','photo',false,'manual',null,null,null,null)
            ) as fields
            """, org, template);
        sql.update("""
            insert into journal(organization_id,id,template_id,template_version,name,location_id,status,created_by_uid)
            values (?,?,?,0,'Журнал',1,'active',?)
            """, org, journal, template, author);
        sql.query("select name,id from journal_field where journal_id=?", rs -> {
            fields.put(rs.getString(1), rs.getString(2));
        }, journal);
    }

    private String body(String values, String... skips) {
        String body = """
            {"schemaVersion":0,"clientDate":"2028-02-29","values":{%s},"skippedColumns":%s}
            """.formatted(values, json.writeValueAsString(skips));
        for (var field : fields.entrySet()) {
            body = body.replace("\"" + field.getKey() + "\"", "\"" + field.getValue() + "\"");
        }
        return body;
    }

    private ResultActions send(String key, String body) throws Exception {
        return mvc.perform(post(url).requestAttr(REQUEST_ATTRIBUTE, access).header("Idempotency-Key", key)
            .contentType("application/json").content(body));
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    @Test
    void persistsTypedCellsServerMetadataAndAudit() throws Exception {
        var start = Instant.now().minusSeconds(1);
        String request = body("""
            "text":"  осмотр  ","num":-0.1234567890123456789,"flag":false,"next":"2028-03-01",
            "staff":"%s","branch":1,"now":true
            """.formatted(other));
        var result = send("original", request).andExpect(status().isCreated());
        var row = read(result);
        var values = row.get("values");
        assertEquals(author.toString(), row.get("authorUid").asString());
        assertTrue(Instant.parse(row.get("createdAt").asString()).isAfter(start));
        assertEquals(1, values.get(fields.get("№")).asInt());
        assertEquals("осмотр", values.get(fields.get("text")).asString());
        assertEquals("2028-02-29", values.get(fields.get("today")).asString());
        assertEquals("2028-03-01", values.get(fields.get("next")).asString());
        assertEquals(author.toString(), values.get(fields.get("author")).asString());
        assertEquals(2, values.get(fields.get("primary")).asInt());
        assertEquals(other.toString(), values.get(fields.get("staff")).asString());
        assertEquals(1, values.get(fields.get("branch")).asInt());
        assertFalse(values.get(fields.get("flag")).booleanValue());
        assertEquals("OUT_OF_RANGE", row.get("warnings").get(0).get("code").asString());
        assertEquals("pending", row.get("states").get(fields.get("later")).asString());
        assertEquals("empty", row.get("states").get(fields.get("photo")).asString());
        assertEquals(author.toString(), values.get(fields.get("now")).get("confirmerUid").asString());
        assertEquals("-0.1234567890123456789", sql.queryForObject(
            "select number_value::text from entry_cell where journal_id=? and field_type='number'", String.class, journal));
        assertEquals(author, sql.queryForObject(
            "select actor_uid from audit_event where journal_id=? and event_type='entry_created'", UUID.class, journal));
        var location = result.andReturn().getResponse().getHeader("Location");
        assertEquals(row, read(mvc.perform(get(location).requestAttr(REQUEST_ATTRIBUTE, access)).andExpect(status().isOk())));
        assertEquals(row, read(send("original", request).andExpect(status().isCreated())));
    }

    @Test
    void rejectsInvalidInputWithoutConsumingNumberOrKey() throws Exception {
        String base = "\"text\":\"valid\",\"now\":true,";
        for (String invalid : List.of(
            "\"num\":\"9\"", "\"next\":\"2026-02-29\"", "\"next\":5", "\"flag\":1", "\"staff\":\"missing\"",
            "\"staff\":\"" + UUID.randomUUID() + "\"", "\"branch\":3", "\"branch\":1.2", "\"unknown\":null",
            "\"author\":\"" + other + "\"", "\"primary\":1", "\"today\":\"2000-01-01\"", "\"№\":7",
            "\"later\":true", "\"photo\":\"data:image/png;base64,abc\""
        )) {
            send("retry", body(base + invalid)).andExpect(status().is(422));
        }
        for (String invalid : List.of(
            body("\"now\":true"), body("\"text\":\"   \",\"now\":true"), body("\"text\":\"x\""),
            body("\"now\":true", "text", "№"), body("\"now\":true", "text", "text"),
            body("\"now\":true", "text", "unknown"), body("\"now\":true", "text", "now")
        )) {
            send("retry", invalid).andExpect(status().is(422));
        }
        send("retry", body(base + "\"num\":0").replace("Version\":0", "Version\":1"))
            .andExpect(status().isConflict());
        send("retry", body(base + "\"num\":0,\"num\":1")).andExpect(status().isBadRequest());
        send("retry", body(base + "\"num\":0").replace("{\"schema", "{\"authorUid\":\"" + other + "\",\"schema"))
            .andExpect(status().isBadRequest());
        assertEquals(0, count("journal_entry"));
        assertEquals(0, count("audit_event"));
        var result = read(send("retry", body(base + "\"num\":0")).andExpect(status().isCreated()));
        assertEquals(1, result.get("number").asLong());
        assertEquals(0, result.get("values").get(fields.get("num")).asInt());
        assertTrue(result.get("warnings").isEmpty());
    }

    private int count(String table) {
        return sql.queryForObject("select count(*) from " + table + " where journal_id=?", Integer.class, journal);
    }

    @Test
    void skipsRequiredAutomaticAndConfirmationFieldsAndAllowsRetryAfterClosing() throws Exception {
        sql.update("update directory_member set primary_location_id=null where member_uid=?", author);
        send("skip", body("", "text", "author", "today", "now", "later")).andExpect(status().is(422));
        String request = body("", "text", "author", "today", "now", "later", "primary");
        var row = read(send("skip", request).andExpect(status().isCreated()));
        assertEquals(6, row.get("skippedColumns").size());
        for (var id : row.get("skippedColumns")) {
            assertTrue(row.get("values").get(id.asString()).isNull());
            assertEquals("skipped", row.get("states").get(id.asString()).asString());
        }
        assertEquals(0, count("cell_confirmation"));
        sql.update("update journal set status='completed',completed_at=now() where id=?", journal);
        send("new", request).andExpect(status().isConflict());
        assertEquals(row, read(send("skip", request).andExpect(status().isCreated())));
        assertEquals(row, read(mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, access))).get("items").get(0));
        assertEquals(1, count("audit_event"));
    }

    @Test
    void concurrentSubmissionsCommitOneEntryAndOneAuditEvent() throws Exception {
        String request = body("\"text\":\"OK\",\"num\":8,\"now\":true");
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                gate.await();
                return read(send("same", request).andExpect(status().isCreated()));
            });
            var second = pool.submit(() -> {
                gate.countDown();
                return read(send("same", body("\"now\":true,\"num\":8,\"text\":\"OK\""))
                    .andExpect(status().isCreated()));
            });
            var row = first.get(15, TimeUnit.SECONDS);
            assertEquals(row, second.get(15, TimeUnit.SECONDS));
            assertTrue(row.get("warnings").isEmpty());
        }
        send("same", request.replace("OK", "changed")).andExpect(status().isConflict());
        assertEquals(1, count("journal_entry"));
        assertEquals(1, count("audit_event"));
        assertEquals(1, count("cell_confirmation"));
    }

    @Test
    void checksAccessOnEveryRequestAndSeparatesKeysByAuthor() throws Exception {
        var request = body("", "text", "now");
        mvc.perform(post(url).header("Idempotency-Key", "k").contentType("application/json").content(request))
            .andExpect(status().isUnauthorized());
        mvc.perform(post(url).requestAttr(REQUEST_ATTRIBUTE, access).contentType("application/json").content(request))
            .andExpect(status().isBadRequest());
        var row = read(send("k", request).andExpect(status().isCreated()));
        for (var denied : List.of(
            new JournalAccess(org, author, access.role(), Set.of(2L)),
            new JournalAccess(org + 100, author, access.role(), Set.of(1L))
        )) {
            mvc.perform(get(url).requestAttr(REQUEST_ATTRIBUTE, denied)).andExpect(status().isNotFound());
            mvc.perform(get(url + "/" + row.get("id").asString()).requestAttr(REQUEST_ATTRIBUTE, denied))
                .andExpect(status().isNotFound());
            mvc.perform(post(url).requestAttr(REQUEST_ATTRIBUTE, denied).header("Idempotency-Key", "k")
                .contentType("application/json").content(request)).andExpect(status().isNotFound());
        }
        var colleague = new JournalAccess(org, other, access.role(), Set.of(1L));
        var second = read(mvc.perform(post(url).requestAttr(REQUEST_ATTRIBUTE, colleague).header("Idempotency-Key", "k")
            .contentType("application/json").content(request)).andExpect(status().isCreated()));
        assertEquals(other.toString(), second.get("authorUid").asString());
        assertEquals(2, second.get("number").asLong());
    }

    @Test
    void cursorIsStableAcrossNewWrites() throws Exception {
        var request = body("", "text", "now", "later");
        send("one", request).andExpect(status().isCreated());
        send("two", request).andExpect(status().isCreated());
        var page = read(mvc.perform(get(url + "?limit=1").requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(status().isOk()));
        assertEquals(2, page.get("items").get(0).get("number").asInt());
        send("three", request).andExpect(status().isCreated());
        var next = read(mvc.perform(get(url).param("cursor", page.get("nextCursor").asString())
            .requestAttr(REQUEST_ATTRIBUTE, access)).andExpect(status().isOk()));
        assertEquals(1, next.get("items").size());
        assertEquals(1, next.get("items").get(0).get("number").asInt());
        assertTrue(next.get("nextCursor").isNull());
        mvc.perform(get(url + "?limit=101").requestAttr(REQUEST_ATTRIBUTE, access)).andExpect(status().isBadRequest());
        mvc.perform(get(url + "?cursor=0").requestAttr(REQUEST_ATTRIBUTE, access)).andExpect(status().isBadRequest());
    }

    @Test
    void readsAttachmentMetadataWithoutExposingTheStorageKey() throws Exception {
        var row = read(send("image", body("", "text", "now", "later")).andExpect(status().isCreated()));
        var id = UUID.fromString(row.get("id").asString());
        transactions.executeWithoutResult(tx -> {
            sql.update("update entry_cell set state='filled' where entry_id=? and field_type='image'", id);
            sql.update("""
                insert into cell_attachment(organization_id,journal_id,entry_id,field_id,storage_key,
                    original_name,media_type,size_bytes,sha256)
                values (?,?,?,?,'internal-path','scan.png','image/png',50,repeat('a',64))
                """, org, journal, id, UUID.fromString(fields.get("photo")));
        });
        var result = read(mvc.perform(get(url + "/" + id).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(status().isOk()));
        assertEquals("scan.png", result.get("values").get(fields.get("photo")).get("originalName").asString());
        assertFalse(result.toString().contains("internal-path"));
    }

    @Test
    void checksClientDateOnlyWhenNeededAndIgnoresScheduleForSaving() throws Exception {
        sql.update("""
            insert into journal_schedule(organization_id,journal_id,starts_on,frequency,interval_count)
            values (?,?,'2099-12-01','day',1)
            """, org, journal);
        var request = body("", "text", "now").replace("\"clientDate\":\"2028-02-29\",", "");
        send("date", request).andExpect(status().is(422));
        send("date", body("", "text", "now").replace("2028-02-29", "2027-02-29")).andExpect(status().is(422));
        send("date", body("", "text", "now", "today").replace("\"clientDate\":\"2028-02-29\",", ""))
            .andExpect(status().isCreated());
    }
}
