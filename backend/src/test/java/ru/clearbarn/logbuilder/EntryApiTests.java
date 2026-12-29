package ru.clearbarn.logbuilder;

import jakarta.persistence.EntityManager;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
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
import javax.imageio.ImageIO;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import ru.clearbarn.logbuilder.access.JournalAccess;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import org.springframework.http.HttpMethod;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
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
    private final JournalAccess colleague = new JournalAccess(org, other, JournalAccess.Role.MANAGER, Set.of(1L));
    private final UUID journal = UUID.randomUUID();
    private final JournalAccess access = new JournalAccess(org, author, JournalAccess.Role.EMPLOYEE, Set.of(1L, 2L));
    private final String url = "/api/v1/journals/" + journal + "/entries";
    private final String history = "/api/v1/journals/" + journal + "/history";
    private final Map<String, String> fields = new HashMap<>();

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate sql;
    @Autowired ObjectMapper json;
    @Autowired TransactionTemplate transactions;
    @Autowired EntityManager entities;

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
    void exportsTheSameEventsAndSnapshotColumnsAsHistory() throws Exception {
        String expression = "=1+2";
        var image = new MockMultipartFile(fields.get("photo"), "осмотр.png", "image/png", image("png", 0xff0000));
        upload(access, "report", body("\"text\":\"=1+2\",\"num\":-9,\"now\":true", "next"), image)
            .andExpect(status().isCreated());
        send("other", body("\"text\":\"Вторая строка\"", "now", "later")).andExpect(status().isCreated());
        var filter = "?eventType=entry_created&locationId=1";
        var items = read(mvc.perform(get(history + filter).requestAttr(REQUEST_ATTRIBUTE, access))).get("items");
        assertEquals(2, items.size());
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(export("xlsx", filter)))) {
            var sheet = book.getSheetAt(0);
            assertEquals(4, sheet.getPhysicalNumberOfRows());
            assertEquals("Журнал", sheet.getRow(0).getCell(0).getStringCellValue());
            assertEquals("photo", sheet.getRow(1).getCell(17).getStringCellValue());
            for (int i = 0; i < items.size(); i++) {
                assertEquals(items.get(i).get("entry").get("number").asLong(),
                    Long.parseLong(sheet.getRow(i + 2).getCell(0).getStringCellValue()));
            }
            var row = sheet.getRow(3);
            assertEquals(CellType.STRING, row.getCell(6).getCellType());
            assertEquals(expression, row.getCell(6).getStringCellValue());
            assertEquals(items.get(1).at("/entry/createdAt").asString().substring(0, 10), row.getCell(10).getStringCellValue());
            assertEquals("—", row.getCell(11).getStringCellValue());
            assertEquals("Ожидает подтверждения", row.getCell(15).getStringCellValue());
            assertTrue(row.getCell(16).getStringCellValue().contains("Автор (Сотрудник)"));
            assertTrue(row.getCell(17).getStringCellValue().contains("осмотр.png"));
            assertEquals("num вне диапазона", row.getCell(18).getStringCellValue());
        }
        try (var pdf = Loader.loadPDF(export("pdf", filter))) {
            var text = new PDFTextStripper().getText(pdf);
            assertEquals(2, pdf.getNumberOfPages());
            assertEquals(2, text.split("ИСТОРИЯ ЖУРНАЛА", -1).length - 1);
            assertTrue(text.indexOf("Вторая строка") >= 0 && text.indexOf("Вторая строка") < text.indexOf(expression));
            for (var value : List.of(items.get(1).at("/entry/createdAt").asString().substring(0, 10), "—", "Ожидает подтверждения", "Автор (Сотрудник)",
                    "осмотр.png", "num вне диапазона")) {
                assertTrue(text.contains(value), text);
            }
        }
    }

    private byte[] export(String format, String filter) throws Exception {
        var response = mvc.perform(get(history + "/export." + format + filter).requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(status().isOk()).andReturn().getResponse();
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertTrue(response.getHeader("Content-Disposition").contains(journal + "." + format));
        return response.getContentAsByteArray();
    }

    @Test
    void exportIncludesEveryBatchEvenWhenTimestampsAreEqual() throws Exception {
        var id = read(send("batch", body("", "now", "later", "text"))).get("id").asString();
        sql.update("""
            insert into audit_event(organization_id,id,journal_id,entry_id,event_type,actor_uid,
                actor_name_snapshot,actor_role_snapshot,occurred_at,request_id)
            select ?,gen_random_uuid(),?,?,'entry_created',?,'Участник ' || n,'manager',now(),gen_random_uuid()
                from generate_series(1,101) n
            """, org, journal, UUID.fromString(id), other);
        var actors = sql.queryForList("""
            select actor_name_snapshot from audit_event where journal_id=? and actor_uid=? order by occurred_at desc,id
            """, String.class, journal, other);
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(export("xlsx", "?actorUid=" + other)))) {
            var sheet = book.getSheetAt(0);
            assertEquals(103, sheet.getPhysicalNumberOfRows());
            for (int i = 0; i < actors.size(); i++) {
                assertEquals(actors.get(i), sheet.getRow(i + 2).getCell(3).getStringCellValue());
            }
        }
    }

    @Test
    void exportEnforcesAccessAndHandlesEmptyFiltersAndPageBreaks() throws Exception {
        var outsider = new JournalAccess(org, author, JournalAccess.Role.OWNER, Set.of(3L));
        for (String extension : List.of("xlsx", "pdf")) {
            var path = history + "/export." + extension;
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).requestAttr(REQUEST_ATTRIBUTE, outsider)).andExpect(status().isNotFound());
            mvc.perform(get(path).requestAttr(REQUEST_ATTRIBUTE, access).param("locationId", "2"))
                .andExpect(status().isNotFound());
            mvc.perform(get(path).requestAttr(REQUEST_ATTRIBUTE, access).param("eventType", "unknown"))
                .andExpect(status().isBadRequest());
        }
        send("long", body("\"text\":\"" + "Длинное ".repeat(600) + "конец\"", "now", "later"))
            .andExpect(status().isCreated());
        try (var pdf = Loader.loadPDF(export("pdf", "?actorUid=" + other))) {
            assertTrue(new PDFTextStripper().getText(pdf).contains("Нет событий"));
        }
        try (var pdf = Loader.loadPDF(export("pdf", ""))) {
            var text = new PDFTextStripper().getText(pdf);
            assertTrue(pdf.getNumberOfPages() > 1);
            assertEquals(pdf.getNumberOfPages(), text.split("ИСТОРИЯ ЖУРНАЛА", -1).length - 1);
            assertTrue(text.contains("конец"));
        }
    }

    @Test
    void historyUsesBothInclusiveUtcDatesAndPaginatesTiesByUuid() throws Exception {
        var id = UUID.fromString(read(send("history", body("", "now", "later", "text"))).get("id").asString());
        var times = List.of("2028-02-28T23:59:59Z", "2028-02-29T00:00:00Z", "2028-02-29T00:00:00Z",
            "2028-03-01T23:59:59.999999Z", "2028-03-02T00:00:00Z");
        for (String time : times) {
            sql.update("""
                insert into audit_event(organization_id,id,journal_id,entry_id,event_type,actor_uid,
                    actor_name_snapshot,actor_role_snapshot,occurred_at,request_id)
                values (?,gen_random_uuid(),?,?,'entry_created',?,'Автор','employee',?::timestamptz,gen_random_uuid())
                """, org, journal, id, other, time);
        }
        var expected = sql.queryForList("""
            select id::text from audit_event where journal_id=? and actor_uid=? and occurred_at >= '2028-02-29 00:00Z'
                and occurred_at < '2028-03-02 00:00Z' order by occurred_at desc,id
            """, String.class, journal, other);
        assertEquals(3, expected.size());
        String cursor = null;
        for (var event : expected) {
            var request = get(history).requestAttr(REQUEST_ATTRIBUTE, access).param("limit", "1")
                .param("actorUid", other.toString()).param("from", "2028-02-29").param("to", "2028-03-01").param("locationId", "1");
            if (cursor != null) request.param("cursor", cursor);
            var page = read(mvc.perform(request).andExpect(status().isOk()));
            assertEquals(1, page.get("items").size());
            assertEquals(event, page.get("items").get(0).get("id").asString());
            cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asString();
        }
        assertNull(cursor);
    }

    @Test
    void historySeparatesActorFromAuthorAndScopesEveryFilter() throws Exception {
        var id = read(send("one", body("\"now\":true", "text"))).get("id").asString();
        mvc.perform(post(cell(id, "later") + "/confirm").requestAttr(REQUEST_ATTRIBUTE, colleague))
            .andExpect(status().isOk());
        send("two", body("", "now", "text")).andExpect(status().isCreated());
        sql.update("update directory_member set full_name='Другое имя' where member_uid=?", other);
        var page = read(mvc.perform(get(history).requestAttr(REQUEST_ATTRIBUTE, access)
            .param("actorUid", other.toString()).param("authorUid", author.toString())
            .param("entryId", id).param("eventType", "entry_confirmed")).andExpect(status().isOk()));
        assertEquals(1, page.get("items").size());
        var event = page.get("items").get(0);
        assertEquals("Коллега", event.get("actorName").asString());
        assertEquals(fields.get("later"), event.get("columnId").asString());
        assertEquals(id, event.get("entry").get("id").asString());
        assertEquals(2, read(mvc.perform(get(history).requestAttr(REQUEST_ATTRIBUTE, access)
            .param("eventType", "entry_created"))).get("items").size());
        mvc.perform(get(history)).andExpect(status().isUnauthorized());
        for (var outsider : List.of(new JournalAccess(org, author, JournalAccess.Role.OWNER, Set.of(2L)),
                new JournalAccess(org + 1, author, JournalAccess.Role.OWNER, Set.of(1L)))) {
            mvc.perform(get(history).requestAttr(REQUEST_ATTRIBUTE, outsider).param("locationId", "1"))
                .andExpect(status().isNotFound());
        }
        mvc.perform(get(history).requestAttr(REQUEST_ATTRIBUTE, access).param("locationId", "2"))
            .andExpect(status().isNotFound());
        for (var query : List.of("from=2028-02-30", "from=2028-01-02&to=2028-01-01",
                "cursor=bad", "limit=101", "eventType=journal_created")) {
            mvc.perform(get(history + "?" + query).requestAttr(REQUEST_ATTRIBUTE, access))
                .andExpect(status().isBadRequest());
        }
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
        assertEquals(row.get("createdAt").asString().substring(0, 10), values.get(fields.get("today")).asString());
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

    private String cell(String id, String field) {
        return url + "/" + id + "/cells/" + fields.get(field);
    }

    @Test
    void auditsNormalizedValuesAndBothSignaturesWithoutFileBytesOrRequestSecrets() throws Exception {
        var photo = fields.get("photo");
        var file = new MockMultipartFile(photo, "photo.png", "image/png", image("png", 0));
        String request = body("\"text\":\"  Проверка  \",\"flag\":false,\"now\":true", "num");
        var row = read(upload(access, "private-retry-key", request, file).andExpect(status().isCreated()));
        var id = row.get("id").asString();
        var confirm = cell(id, "later") + "/confirm";
        mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, colleague)).andExpect(status().isOk());
        upload(access, "private-retry-key", request, file).andExpect(status().isCreated());
        mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, colleague)).andExpect(status().isConflict());
        assertEquals(3, count("audit_event"));
        var events = sql.queryForList("""
            select event_type, actor_uid, actor_name_snapshot, actor_role_snapshot, request_id,
                   before_data::text as old_data, after_data::text as new_data
            from audit_event where organization_id=? and journal_id=? and entry_id=?::uuid
              and template_id=(select template_id from journal where organization_id=? and id=?)
            order by case when event_type='entry_created' then 0
                          when after_data->>'timing'='on_entry' then 1 else 2 end
            """, org, journal, id, org, journal);
        assertEquals(3, events.size());
        var created = events.getFirst();
        var inline = events.get(1);
        var deferred = events.getLast();
        assertEquals("entry_created", created.get("event_type"));
        assertEquals("entry_confirmed", inline.get("event_type"));
        assertEquals("entry_confirmed", deferred.get("event_type"));
        assertEquals(created.get("request_id"), inline.get("request_id"));
        assertNotEquals(created.get("request_id"), deferred.get("request_id"));
        assertEquals(author, inline.get("actor_uid"));
        assertEquals("employee", inline.get("actor_role_snapshot"));
        assertEquals(other, deferred.get("actor_uid"));
        assertEquals("Коллега", deferred.get("actor_name_snapshot"));
        assertEquals("manager", deferred.get("actor_role_snapshot"));
        var snapshot = json.readTree((String) created.get("new_data"));
        assertEquals("Проверка", snapshot.get("values").get(fields.get("text")).asString());
        assertFalse(snapshot.get("values").get(fields.get("flag")).booleanValue());
        assertEquals(row.get("values").get(photo), snapshot.get("values").get(photo));
        assertEquals(row.get("states"), snapshot.get("states"));
        assertEquals("pending", snapshot.get("states").get(fields.get("later")).asString());
        assertEquals(row.get("skippedColumns"), snapshot.get("skippedColumns"));
        assertFalse(snapshot.toString().contains("private-retry-key"));
        assertNull(inline.get("old_data"));
        assertEquals(fields.get("now"), json.readTree((String) inline.get("new_data")).get("columnId").asString());
        assertEquals("pending", json.readTree((String) deferred.get("old_data")).get("state").asString());
        var signed = json.readTree((String) deferred.get("new_data"));
        assertEquals("deferred", signed.get("timing").asString());
        assertEquals("filled", signed.get("state").asString());
        assertEquals(other.toString(), signed.get("confirmerUid").asString());
        assertEquals(fields.get("later"), signed.get("columnId").asString());
        assertThrows(DataIntegrityViolationException.class, () -> sql.update(
            "update audit_event set event_type='altered' where journal_id=?", journal));
        assertThrows(DataIntegrityViolationException.class, () -> sql.update(
            "delete from audit_event where journal_id=?", journal));
    }

    @Test
    void rollingBackTheWriteAlsoRollsBackItsAuditAndGeneratedNumber() throws Exception {
        var request = body("\"now\":true", "text");
        transactions.executeWithoutResult(tx -> {
            assertDoesNotThrow(() -> send("rollback", request).andExpect(status().isCreated()));
            entities.flush();
            assertEquals(2, count("audit_event"));
            assertEquals(1, count("cell_confirmation"));
            tx.setRollbackOnly();
        });
        assertEquals(0, count("audit_event"));
        assertEquals(0, count("cell_confirmation"));
        assertEquals(0, count("journal_entry"));
        var retried = read(send("rollback", request).andExpect(status().isCreated()));
        assertEquals(1, retried.get("number").asLong());
        assertEquals(2, count("audit_event"));
    }

    @Test
    void archivedJournalRejectsNewWritesButAllowsExactRetriesAndReadingExistingFiles() throws Exception {
        var request = body("\"now\":true", "text", "later");
        var file = new MockMultipartFile(fields.get("photo"), "photo.png", "image/png", image("png", 0));
        var row = read(upload(access, "original", request, file).andExpect(status().isCreated()));
        var id = row.get("id").asString();
        mvc.perform(delete("/api/v1/journals/" + journal).param("version", "0").requestAttr(REQUEST_ATTRIBUTE, colleague))
            .andExpect(status().isNoContent());
        send("new", request).andExpect(status().isConflict());
        upload(access, "new", request, file).andExpect(status().isConflict());
        assertEquals(row, read(upload(access, "original", request, file).andExpect(status().isCreated())));
        mvc.perform(post(cell(id, "later") + "/confirm").requestAttr(REQUEST_ATTRIBUTE, colleague))
            .andExpect(status().isConflict());
        mvc.perform(get(cell(id, "photo") + "/image").requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(status().isOk());
        for (String statement : List.of(
            "update journal_entry set version=version+1 where journal_id=?",
            "update entry_cell set state='skipped' where field_type='boolean' and journal_id=?",
            "update cell_attachment set original_name='changed.png' where journal_id=?",
            "update journal set name='changed' where id=?")) {
            assertThrows(DataIntegrityViolationException.class, () -> sql.update(statement, journal));
        }
        assertEquals(1, count("journal_entry"));
        assertEquals(1, count("cell_confirmation"));
        assertEquals(1, count("cell_attachment"));
        assertEquals(3, count("audit_event"));
    }

    @Test
    void signsOnlyPendingCellsAsTheAuthorizedCurrentUser() throws Exception {
        var id = read(send("sign", body("\"now\":true", "text"))).get("id").asString();
        var confirm = cell(id, "later") + "/confirm";
        mvc.perform(post(confirm)).andExpect(status().isUnauthorized());
        mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, access)).andExpect(status().isForbidden());
        mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, access).contentType("application/json")
            .content("{\"confirmerUid\":\"" + other + "\"}")).andExpect(status().is(422));
        mvc.perform(post(cell(id, "now") + "/confirm").requestAttr(REQUEST_ATTRIBUTE, colleague))
            .andExpect(status().isConflict());
        mvc.perform(post(cell(id, "text") + "/confirm").requestAttr(REQUEST_ATTRIBUTE, colleague))
            .andExpect(status().isNotFound());
        var skipped = read(send("skip", body("", "now", "later", "text"))).get("id").asString();
        mvc.perform(post(cell(skipped, "later") + "/confirm").requestAttr(REQUEST_ATTRIBUTE, colleague))
            .andExpect(status().isConflict());
        assertEquals(1, count("cell_confirmation"));
        var result = read(mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, colleague))
            .andExpect(status().isOk()));
        var signature = result.get("values").get(fields.get("later"));
        assertEquals("filled", result.get("states").get(fields.get("later")).asString());
        assertEquals(other.toString(), signature.get("confirmerUid").asString());
        assertEquals("Коллега", signature.get("fullName").asString());
        assertEquals("manager", signature.get("role").asString());
        assertNotNull(Instant.parse(signature.get("confirmedAt").asString()));
        sql.update("update directory_member set full_name='Новое имя' where member_uid=?", other);
        mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, colleague)).andExpect(status().isConflict());
        var saved = read(mvc.perform(get(url + "/" + id).requestAttr(REQUEST_ATTRIBUTE, access)));
        assertEquals(signature, saved.get("values").get(fields.get("later")));
        assertThrows(DataIntegrityViolationException.class, () -> sql.update(
            "update cell_confirmation set full_name_snapshot='X' where entry_id=?", UUID.fromString(id)));
        assertThrows(DataIntegrityViolationException.class, () -> sql.update(
            "delete from cell_confirmation where entry_id=?", UUID.fromString(id)));
        for (var finalId : List.of(id, skipped)) {
            assertThrows(DataIntegrityViolationException.class, () -> sql.update(
                "update entry_cell set state='pending' where entry_id=? and field_id=?",
                UUID.fromString(finalId), UUID.fromString(fields.get("later"))));
        }
        assertEquals(other, sql.queryForObject("""
            select actor_uid from audit_event where journal_id=? and event_type='entry_confirmed'
            and after_data->>'columnId' = ?
            """, UUID.class, journal, fields.get("later")));
        assertEquals(1, sql.update("update journal set status='completed',completed_at=now() where id=?", journal));
        mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, colleague)).andExpect(status().isConflict());
    }

    @Test
    void enforcesSnapshotRulesForEveryRoleAndRequiresImages() throws Exception {
        var template = UUID.randomUUID();
        var secondJournal = UUID.randomUUID();
        var rules = List.of("anyone", "author", "anyone_except_author", "manager", "owner",
            "manager_or_owner", "selected_members");
        transactions.executeWithoutResult(tx -> {
            sql.update("insert into template(organization_id,id,name,status,created_by_uid) values (?,?,'Rules','active',?)",
                org, template, author);
            for (var rule : rules) {
                var field = UUID.randomUUID();
                sql.update("""
                    insert into template_field(organization_id,id,template_id,position,type,name,required,
                        confirmation_rule,confirmation_timing) values (?,?,?,?,'confirmation',?,true,?,'deferred')
                    """, org, field, template, rules.indexOf(rule), rule, rule);
                if ("selected_members".equals(rule)) {
                    sql.update("insert into template_field_approver values (?,?,?)", org, field, other);
                }
            }
            sql.update("""
                insert into template_field(organization_id,id,template_id,position,type,name,required)
                values (?,gen_random_uuid(),?,7,'image','scan',true)
                """, org, template);
            sql.update("""
                insert into journal(organization_id,id,template_id,template_version,name,location_id,status,created_by_uid)
                values (?,?,?,0,'Проверки',1,'active',?)
                """, org, secondJournal, template, author);
        });
        var columns = new HashMap<String, String>();
        sql.query("select name,id from journal_field where journal_id=?", rs -> {
            columns.put(rs.getString(1), rs.getString(2));
        }, secondJournal);
        String path = "/api/v1/journals/" + secondJournal + "/entries";
        String request = "{\"schemaVersion\":0,\"values\":{}}";
        mvc.perform(post(path).contentType("application/json").content(request)
            .requestAttr(REQUEST_ATTRIBUTE, access).header("Idempotency-Key", "required")).andExpect(status().is(422));
        var row = read(mvc.perform(multipart(path).file(new MockMultipartFile("entry", "entry.json",
                "application/json", request.getBytes(StandardCharsets.UTF_8)))
            .file(new MockMultipartFile(columns.get("scan"), "scan.png", "image/png", image("png", 0)))
            .requestAttr(REQUEST_ATTRIBUTE, access).header("Idempotency-Key", "required"))
            .andExpect(status().isCreated()));
        var owner = new JournalAccess(org, author, JournalAccess.Role.OWNER, Set.of(1L));
        var allowed = Map.of("anyone", access, "author", access, "anyone_except_author", colleague,
            "manager", colleague, "owner", owner, "manager_or_owner", owner, "selected_members", colleague);
        var denied = Map.of("author", colleague, "anyone_except_author", access, "manager", owner,
            "owner", colleague, "manager_or_owner", access, "selected_members", owner);
        for (var rule : rules) {
            var confirm = path + "/" + row.get("id").asString() + "/cells/" + columns.get(rule) + "/confirm";
            if (denied.containsKey(rule)) {
                mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, denied.get(rule))).andExpect(status().isForbidden());
            }
            mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, allowed.get(rule))).andExpect(status().isOk());
        }
    }

    @Test
    void simultaneousRetriesReturnTheSameSignatureAndNeverBypassAccess() throws Exception {
        var id = read(send("pending", body("", "text", "now"))).get("id").asString();
        String key = "retry-signature";
        confirm(id, colleague, "bad key").andExpect(status().isBadRequest());
        confirm(id, access, key).andExpect(status().isForbidden());
        assertEquals(List.of(200, 200), ConcurrentRequests.statuses(
            () -> confirm(id, colleague, key), () -> confirm(id, colleague, key)));
        var signed = read(confirm(id, colleague, key).andExpect(status().isOk()));
        assertFalse(signed.toString().contains(key));
        confirm(id, colleague, "different").andExpect(status().isConflict());
        confirm(id, access, key).andExpect(status().isConflict());
        confirm(id, new JournalAccess(org, other, JournalAccess.Role.MANAGER, Set.of(2L)), key)
            .andExpect(status().isNotFound());
        complete().andExpect(status().isOk());
        assertEquals(signed, read(confirm(id, colleague, key).andExpect(status().isOk())));
        assertEquals(1, count("cell_confirmation"));
        assertEquals(3, count("audit_event"));
    }

    @Test
    void oneKeyCannotSignTwoEntriesInParallel() throws Exception {
        var request = body("", "text", "now");
        var first = read(send("first", request)).get("id").asString();
        var second = read(send("second", request)).get("id").asString();
        assertEquals(List.of(200, 409), ConcurrentRequests.statuses(
            () -> confirm(first, colleague, "same"), () -> confirm(second, colleague, "same")));
        assertEquals(1, count("cell_confirmation"));
        assertEquals(3, count("audit_event"));
        complete().andExpect(status().isConflict());
    }

    @Test
    void completionRacingWithSignatureNeverClosesWithPendingCells() throws Exception {
        var id = read(send("pending", body("", "text", "now"))).get("id").asString();
        var result = ConcurrentRequests.statuses(() -> confirm(id, colleague, "sign"), this::complete);
        assertTrue(result.equals(List.of(200, 200)) || result.equals(List.of(200, 409)), result.toString());
        assertEquals(1, count("cell_confirmation"));
        if (result.contains(409)) complete().andExpect(status().isOk());
        complete().andExpect(status().isConflict());
        assertEquals(3, count("audit_event"));
        assertEquals("completed", sql.queryForObject("select status from journal where id=?", String.class, journal));
    }

    @Test
    void completionAndNewPendingEntryAreMutuallyExclusive() throws Exception {
        var request = body("", "text", "now");
        var result = ConcurrentRequests.statuses(() -> send("pending", request), this::complete);
        var state = sql.queryForObject("select status from journal where id=?", String.class, journal);
        if ("completed".equals(state)) {
            assertEquals(List.of(200, 409), result);
            assertEquals(0, count("journal_entry"));
        } else {
            assertEquals("active", state);
            assertEquals(List.of(201, 409), result);
            assertEquals(1, count("journal_entry"));
        }
        assertEquals(1, count("audit_event"));
    }

    private ResultActions confirm(String id, JournalAccess user, String key) throws Exception {
        return mvc.perform(post(cell(id, "later") + "/confirm").requestAttr(REQUEST_ATTRIBUTE, user)
            .header("Idempotency-Key", key));
    }

    private ResultActions complete() throws Exception {
        return mvc.perform(post("/api/v1/journals/" + journal + "/complete").requestAttr(REQUEST_ATTRIBUTE, colleague)
            .contentType("application/json").content("{\"version\":0}"));
    }

    @Test
    void concurrentConfirmationsHaveOneWinner() throws Exception {
        var id = read(send("pending", body("", "text", "now"))).get("id").asString();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Integer> sign = () -> {
                start.await();
                return mvc.perform(post(cell(id, "later") + "/confirm").requestAttr(REQUEST_ATTRIBUTE, colleague))
                    .andReturn().getResponse().getStatus();
            };
            var first = pool.submit(sign);
            var second = pool.submit(sign);
            start.countDown();
            assertEquals(Set.of(200, 409), Set.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)));
        }
        assertEquals(1, count("cell_confirmation"));
        assertEquals(2, count("audit_event"));
    }

    private byte[] image(String format, int rgb) throws Exception {
        var image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        image.setRGB(1, 1, rgb);
        var out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, format, out));
        return out.toByteArray();
    }

    private ResultActions upload(JournalAccess user, String key, String body, MockMultipartFile... files)
            throws Exception {
        var request = multipart(url).file("entry", body.getBytes(StandardCharsets.UTF_8));
        for (var file : files) request.file(file);
        return mvc.perform(request.requestAttr(REQUEST_ATTRIBUTE, user).header("Idempotency-Key", key));
    }

    @Test
    void uploadsAndDownloadsSupportedImagesWithStableRetries() throws Exception {
        var request = body("", "text", "now", "later");
        var column = fields.get("photo");
        for (var format : List.of("png", "jpeg", "gif", "webp", "avif")) {
            var bytes = image(format, 0xff0000);
            var type = "image/" + format;
            var file = new MockMultipartFile(column, "scan." + format, type, bytes);
            var row = read(upload(access, format, request, file).andExpect(status().isCreated()));
            assertEquals(row, read(upload(access, format, request, file).andExpect(status().isCreated())));
            assertEquals("filled", row.get("states").get(column).asString());
            var metadata = row.get("values").get(column);
            assertEquals(3, metadata.size());
            assertEquals(type, metadata.get("mediaType").asString());
            assertEquals(bytes.length, metadata.get("sizeBytes").asInt());
            var path = cell(row.get("id").asString(), "photo") + "/image";
            var response = mvc.perform(get(path).requestAttr(REQUEST_ATTRIBUTE, colleague)).andExpect(status().isOk())
                .andReturn().getResponse();
            assertEquals(type, response.getContentType());
            assertEquals("no-store", response.getHeader("Cache-Control"));
            assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
            assertArrayEquals(bytes, response.getContentAsByteArray());
        }
        upload(access, "png", request, new MockMultipartFile(column, "scan.png", "image/png", image("png", 0)))
            .andExpect(status().isConflict());
        send("png", request).andExpect(status().isConflict());
        assertEquals(5, count("cell_attachment"));
        assertEquals(5, count("journal_entry"));
        assertEquals(5, count("audit_event"));
    }

    @Test
    void checksAccessForUploadsDownloadsAndConfirmationsAndKeepsClosedImagesReadable() throws Exception {
        var file = new MockMultipartFile(fields.get("photo"), "photo.png", "image/png", image("png", 0));
        var request = body("", "text", "now");
        var row = read(upload(access, "key", request, file).andExpect(status().isCreated()));
        var id = row.get("id").asString();
        var image = cell(id, "photo") + "/image";
        var confirm = cell(id, "later") + "/confirm";
        mvc.perform(get(image)).andExpect(status().isUnauthorized());
        mvc.perform(get(cell(id, "flag") + "/image").requestAttr(REQUEST_ATTRIBUTE, access))
            .andExpect(status().isNotFound());
        for (var denied : List.of(
            new JournalAccess(org, other, colleague.role(), Set.of(2L)),
            new JournalAccess(org, other, colleague.role(), Set.of()),
            new JournalAccess(org + 100, other, colleague.role(), Set.of(1L)))) {
            upload(denied, "key", request, file).andExpect(status().isNotFound());
            mvc.perform(get(image).requestAttr(REQUEST_ATTRIBUTE, denied)).andExpect(status().isNotFound());
            mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, denied)).andExpect(status().isNotFound());
        }
        sql.update("update directory_member set is_removed=true where member_uid=?", other);
        mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, colleague)).andExpect(status().isConflict());
        sql.update("update directory_member set is_removed=false where member_uid=?", other);
        mvc.perform(post(confirm).requestAttr(REQUEST_ATTRIBUTE, colleague)).andExpect(status().isOk());
        sql.update("update journal set status='completed',completed_at=now() where id=?", journal);
        upload(access, "new", request, file).andExpect(status().isConflict());
        mvc.perform(get(image).requestAttr(REQUEST_ATTRIBUTE, access)).andExpect(status().isOk());
    }

    @Test
    void rejectsBadImagesWithoutSavingAnyPartOfTheEntry() throws Exception {
        var request = body("\"now\":true", "text");
        var column = fields.get("photo");
        var png = image("png", 0);
        var file = new MockMultipartFile(column, "scan.png", "image/png", png);
        for (var bad : List.of(
            new MockMultipartFile(column, "x.png", "image/png", new byte[0]),
            new MockMultipartFile(column, "x.png", "image/png", java.util.Arrays.copyOf(png, 25)),
            new MockMultipartFile(column, "x.png", "image/png", new byte[]{1, 2, 3}),
            new MockMultipartFile(column, "x.png", "image/jpeg", png),
            new MockMultipartFile(column, "x.png", "image/svg+xml", png),
            new MockMultipartFile(column, "../x.png", "image/png", png),
            new MockMultipartFile(fields.get("flag"), "x.png", "image/png", png),
            new MockMultipartFile(UUID.randomUUID().toString(), "x.png", "image/png", png))) {
            upload(access, "retry", request, bad).andExpect(status().is(422));
        }
        upload(access, "retry", request, new MockMultipartFile(column, "x.png", "image/png", new byte[1048577]))
            .andExpect(status().is(413));
        upload(access, "retry", request, file, file).andExpect(status().is(422));
        upload(access, "retry", body("", "text", "photo", "now"), file).andExpect(status().is(422));
        upload(access, "retry", body("\"photo\":null", "text", "now"), file).andExpect(status().is(422));
        upload(access, "retry", body("", "now"), file).andExpect(status().is(422));
        assertEquals(0, count("journal_entry"));
        assertEquals(0, count("cell_confirmation"));
        assertEquals(0, count("cell_attachment"));
        assertEquals(0, count("audit_event"));
        var row = read(upload(access, "retry", request, file).andExpect(status().isCreated()));
        assertEquals(1, row.get("number").asInt());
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
    void concurrentDistinctEntriesHaveDistinctNumbersAndMatchingAuditEvents() throws Exception {
        var request = body("", "text", "now", "later");
        assertEquals(List.of(201, 201), ConcurrentRequests.statuses(
            () -> send("first", request), () -> send("second", request)));
        assertEquals(List.of(1L, 2L), sql.queryForList("""
            select e.number from journal_entry e join audit_event a
              on a.organization_id=e.organization_id and a.journal_id=e.journal_id and a.entry_id=e.id
            where e.journal_id=? and a.event_type='entry_created' and e.number=(a.after_data->>'number')::bigint
            order by e.number
            """, Long.class, journal));
        assertEquals(2, count("journal_entry"));
        assertEquals(2, count("audit_event"));
    }

    @Test
    void concurrentRetriesCommitOneEntryAndOneEventPerAction() throws Exception {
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
        assertEquals(List.of("entry_confirmed", "entry_created"), sql.queryForList(
            "select event_type from audit_event where journal_id=? order by event_type", String.class, journal));
        assertEquals(1, sql.queryForObject(
            "select count(distinct request_id) from audit_event where journal_id=?", Integer.class, journal));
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
        send("server-date", request).andExpect(status().isCreated());
        send("date", body("", "text", "now").replace("2028-02-29", "2027-02-29")).andExpect(status().is(422));
        send("date", body("", "text", "now", "today").replace("\"clientDate\":\"2028-02-29\",", ""))
            .andExpect(status().isCreated());
    }

    private ResultActions reopen(String action, int version, JournalAccess actor) throws Exception {
        return mvc.perform(post("/api/v1/journals/" + journal + "/" + action).requestAttr(REQUEST_ATTRIBUTE, actor)
            .contentType("application/json").content("{\"version\":" + version + "}"));
    }

    @Test
    void reopensClosedJournalsWithoutReplacingDataOrRepeatingAudit() throws Exception {
        var row = read(send("initial", body("\"now\":true", "text", "later")));
        var path = "/api/v1/journals/" + journal;
        var schema = read(mvc.perform(get(path).requestAttr(REQUEST_ATTRIBUTE, colleague))).get("columns");
        complete().andExpect(status().isOk());
        reopen("resume", 1, access).andExpect(status().isForbidden());
        reopen("resume", 1, new JournalAccess(org, other, JournalAccess.Role.OWNER, Set.of(2L)))
            .andExpect(status().isNotFound());
        reopen("resume", 0, colleague).andExpect(status().isConflict());
        reopen("restore", 1, colleague).andExpect(status().isConflict());
        reopen("resume", 1, colleague).andExpect(status().isOk());
        reopen("resume", 1, colleague).andExpect(status().isConflict());
        mvc.perform(delete(path).param("version", "2").requestAttr(REQUEST_ATTRIBUTE, colleague))
            .andExpect(status().isNoContent());
        var restored = read(reopen("restore", 3, colleague).andExpect(status().isOk()));
        assertEquals(schema, restored.get("columns"));
        assertTrue(restored.at("/journal/archivedAt").isNull());
        assertTrue(restored.at("/journal/completedAt").isNull());
        reopen("restore", 3, colleague).andExpect(status().isConflict());
        assertEquals(row, read(mvc.perform(get(url + "/" + row.get("id").asString())
            .requestAttr(REQUEST_ATTRIBUTE, access))));
        assertEquals(2, read(send("next", body("", "text", "later", "now"))).get("number").asLong());
        assertEquals(List.of("journal_restored", "journal_resumed"), sql.queryForList("""
            select event_type from audit_event where journal_id=? and event_type in ('journal_resumed','journal_restored')
            order by event_type
            """, String.class, journal));
    }

    @Test
    void resumeRejectsOnlyActiveNamesInSameBranch() throws Exception {
        complete().andExpect(status().isOk());
        sql.update("""
            insert into journal(organization_id,id,template_id,template_version,name,location_id,status,created_by_uid)
            select organization_id,gen_random_uuid(),template_id,template_version,' журнал ',1,'active',created_by_uid
            from journal where id=?
            """, journal);
        reopen("resume", 1, colleague).andExpect(status().isConflict());
        sql.update("update journal set name='Другой' where organization_id=? and id<>?", org, journal);
        sql.update("""
            insert into journal(organization_id,id,template_id,template_version,name,location_id,status,created_by_uid)
            select organization_id,gen_random_uuid(),template_id,template_version,name,2,'active',created_by_uid
            from journal where id=?
            """, journal);
        reopen("resume", 1, colleague).andExpect(status().isOk());
    }

    private ResultActions correction(String id, JournalAccess actor, String data) throws Exception {
        return mvc.perform(patch(url + "/" + id).requestAttr(REQUEST_ATTRIBUTE, actor)
            .contentType("application/json").content(data));
    }

    private String fixText() {
        return """
            {"version":0,"reason":"Опечатка","values":{"%s":"Исправлено"}}
            """.formatted(fields.get("text"));
    }

    @Test
    void correctionsKeepHistoryAndProtectSignatures() throws Exception {
        var id = read(send("a", body("\"text\":\"Было\"", "now"))).get("id").asString();
        correction(id, access, fixText()).andExpect(status().isForbidden());
        correction(id, new JournalAccess(org, other, JournalAccess.Role.OWNER, Set.of(1L)), fixText())
            .andExpect(status().isForbidden());
        correction(id, new JournalAccess(org, other, JournalAccess.Role.MANAGER, Set.of(2L)), fixText())
            .andExpect(status().isNotFound());
        correction(id, colleague, fixText().replace("Опечатка", "  ")).andExpect(status().is(422));
        for (String invalid : List.of("later","now","№","author","num")) {
            correction(id, colleague, fixText().replace(fields.get("text"),fields.get(invalid)))
                .andExpect(status().is(422));
        }
        var result = read(correction(id, colleague, fixText()).andExpect(status().isOk()));
        assertEquals(1, result.get("version").asInt());
        assertEquals(author.toString(), result.get("authorUid").asString());
        correction(id, colleague, fixText()).andExpect(status().isConflict());
        confirm(id, colleague, "confirmed").andExpect(status().isOk());
        correction(id, colleague, fixText().replace(":0", ":1")).andExpect(status().isConflict());
        var events = read(mvc.perform(get(history).requestAttr(REQUEST_ATTRIBUTE, colleague)
            .param("eventType","entry_corrected")).andExpect(status().isOk())).get("items");
        assertEquals(1, events.size());
        var event = events.get(0);
        assertEquals(other.toString(), event.get("actorUid").asString());
        assertEquals("Опечатка", event.at("/after/reason").asString());
        assertEquals("Было", event.at("/before/values/" + fields.get("text")).asString());
        assertEquals("Исправлено", event.at("/after/values/" + fields.get("text")).asString());
        try (var pdf = Loader.loadPDF(export("pdf","?eventType=entry_created"))) {
            assertTrue(new PDFTextStripper().getText(pdf).contains("Исправлено"));
        }
        try (var xlsx = new XSSFWorkbook(new ByteArrayInputStream(export("xlsx","?eventType=entry_created")))) {
            assertEquals("Исправлено", xlsx.getSheetAt(0).getRow(2).getCell(6).getStringCellValue());
        }
    }

    @Test
    void correctionRacingSignatureCannotChangeSignedValue() throws Exception {
        var id = read(send("race", body("\"text\":\"До\"", "now"))).get("id").asString();
        var result = ConcurrentRequests.statuses(() -> correction(id, colleague, fixText()),
            () -> confirm(id, colleague, "sign"));
        assertTrue(result.equals(List.of(200, 200)) || result.equals(List.of(200, 409)));
        assertEquals(1, count("cell_confirmation"));
        var entry = read(mvc.perform(get(url + "/" + id).requestAttr(REQUEST_ATTRIBUTE, access)));
        assertEquals(result.contains(409) ? "До" : "Исправлено",entry.get("values").get(fields.get("text")).asString());
        assertThrows(DataIntegrityViolationException.class, () -> sql.update(
            "update entry_cell set text_value='x' where entry_id=? and field_type='text'", UUID.fromString(id)));
    }

    @Test
    void correctionRejectsClosedAndInlineSignedRecords() throws Exception {
        var id = read(send("closed", body("", "now","text","later"))).get("id").asString();
        var signed = read(send("inline", body("\"now\":true", "text","later"))).get("id").asString();
        correction(signed, colleague, fixText()).andExpect(status().isConflict());
        complete().andExpect(status().isOk());
        correction(id, colleague, fixText()).andExpect(status().isConflict());
        mvc.perform(delete("/api/v1/journals/" + journal).param("version","1").requestAttr(REQUEST_ATTRIBUTE,colleague))
            .andExpect(status().isNoContent());
        correction(id, colleague, fixText()).andExpect(status().isConflict());
    }

    @Test
    void additionalTypesRoundTripThroughSnapshotHistoryAndExports() throws Exception {
        var definition = """
            {"name":"Проверка","columns":[
                {"type":"comment","name":"Заметка","description":"Две строки","required":true},
                {"type":"select","name":"Осмотр","options":["Да","Нет"],"required":true},
                {"type":"checkbox","name":"Готово","required":false}]}
            """;
        for (String invalid : List.of("[]", "[\"Да\",\" Да \"]", "[\" \"]", "[null]", "[42]")) {
            mvc.perform(post("/api/v1/templates").requestAttr(REQUEST_ATTRIBUTE,colleague)
                .contentType("application/json").content(definition.replace("[\"Да\",\"Нет\"]",invalid)))
                .andExpect(status().is4xxClientError());
        }
        var template = read(mvc.perform(post("/api/v1/templates").requestAttr(REQUEST_ATTRIBUTE,colleague)
            .contentType("application/json").content(definition)).andExpect(status().isCreated()));
        var card = read(mvc.perform(post("/api/v1/journals").requestAttr(REQUEST_ATTRIBUTE,colleague)
            .contentType("application/json").content("""
            {"name":"Новые поля","templateId":"%s","templateVersion":0,"locationId":1}
            """.formatted(template.at("/template/id").asString()))).andExpect(status().isCreated()));
        assertEquals("Две строки",card.at("/columns/0/description").asString());
        assertEquals(template.at("/columns/1/options"),card.at("/columns/1/options"));
        var path = "/api/v1/journals/" + card.at("/journal/id").asString();
        var note = card.at("/columns/0/id").asString();
        var choice = card.at("/columns/1/id").asString();
        var flag = card.at("/columns/2/id").asString();
        var request = """
            {"schemaVersion":0,"values":{"%s":"Первая\\nВторая","%s":"Да","%s":false}}
            """.formatted(note, choice, flag);
        mvc.perform(post(path + "/entries").requestAttr(REQUEST_ATTRIBUTE, access).header("Idempotency-Key","bad")
            .contentType("application/json").content(request.replace("Да","Иное"))).andExpect(status().is(422));
        var entry = read(mvc.perform(post(path + "/entries").requestAttr(REQUEST_ATTRIBUTE, access)
            .header("Idempotency-Key","fields").contentType("application/json").content(request))
            .andExpect(status().isCreated()));
        assertEquals("Первая\nВторая",entry.get("values").get(note).asString());
        assertFalse(entry.get("values").get(flag).booleanValue());
        assertEquals(entry, read(mvc.perform(get(path + "/history").requestAttr(REQUEST_ATTRIBUTE, access)))
            .at("/items/0/entry"));
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(mvc.perform(get(path + "/history/export.xlsx")
                .requestAttr(REQUEST_ATTRIBUTE,access)).andReturn().getResponse().getContentAsByteArray()))) {
            var row = book.getSheetAt(0).getRow(2);
            assertEquals("Первая\nВторая",row.getCell(5).getStringCellValue());
            assertEquals("Да",row.getCell(6).getStringCellValue());
            assertEquals("Нет",row.getCell(7).getStringCellValue());
        }
        try (var pdf = Loader.loadPDF(mvc.perform(get(path + "/history/export.pdf").requestAttr(REQUEST_ATTRIBUTE,access))
                .andReturn().getResponse().getContentAsByteArray())) {
            var text = new PDFTextStripper().getText(pdf);
            for (var value : List.of("Первая","Вторая","Да","Нет")) assertTrue(text.contains(value));
        }
    }

    @Test
    void zoneOverrideSurvivesDirectoryRefreshAndProtectsScope() throws Exception {
        var path = "/api/v1/directory/locations/1/time-zone";
        var owner = new JournalAccess(org, author, JournalAccess.Role.OWNER, Set.of(1L));
        var zone = "{\"timeZone\":\"Asia/Yekaterinburg\"}";
        assertEquals("UTC", read(mvc.perform(get(path).requestAttr(REQUEST_ATTRIBUTE, access))).get("timeZone").asString());
        mvc.perform(put(path).requestAttr(REQUEST_ATTRIBUTE,colleague).contentType("application/json").content(zone))
            .andExpect(status().isForbidden());
        mvc.perform(put(path.replace("/1/", "/2/")).requestAttr(REQUEST_ATTRIBUTE,owner)
            .contentType("application/json").content(zone)).andExpect(status().isNotFound());
        mvc.perform(put(path).requestAttr(REQUEST_ATTRIBUTE,owner).contentType("application/json")
            .content("{\"timeZone\":\"+05:00\"}")).andExpect(status().is(422));
        mvc.perform(put(path).requestAttr(REQUEST_ATTRIBUTE,owner).contentType("application/json").content(zone))
            .andExpect(status().isOk());
        sql.update("update directory_location set source_payload='{\"time_zone\":\"Europe/Moscow\"}' where organization_id=?",org);
        var options = read(mvc.perform(get("/api/v1/directory/options").requestAttr(REQUEST_ATTRIBUTE,access)));
        assertEquals("Asia/Yekaterinburg",options.at("/locations/0/timeZone").asString());
        assertEquals("Europe/Moscow",options.at("/locations/1/timeZone").asString());
        var row = read(send("zone",body("", "text","now")));
        assertEquals(Instant.parse(row.get("createdAt").asString()).atZone(java.time.ZoneId.of("Asia/Yekaterinburg"))
            .toLocalDate().toString(),row.get("values").get(fields.get("today")).asString());
        var setting = read(mvc.perform(delete(path).requestAttr(REQUEST_ATTRIBUTE,owner)).andExpect(status().isOk()));
        assertEquals("Europe/Moscow",setting.get("timeZone").asString());
        assertEquals("directory",setting.get("source").asString());
    }

    @Test
    void historyUsesLocalMidnightAndBothCalendarBoundaries() throws Exception {
        var id = read(send("midnight",body("", "text","now"))).get("id").asString();
        sql.update("update directory_location set zone_override='Asia/Yekaterinburg' where organization_id=?",org);
        for (String instant : List.of("2026-12-01T18:59:59Z","2026-12-01T19:00:00Z",
                "2026-12-02T18:59:59.999999Z","2026-12-02T19:00:00Z")) {
            sql.update("""
                insert into audit_event(organization_id,id,journal_id,entry_id,event_type,actor_uid,
                    actor_name_snapshot,actor_role_snapshot,occurred_at,request_id)
                values (?,gen_random_uuid(),?,?,'entry_created',?,'Смена','employee',?::timestamptz,gen_random_uuid())
                """,org,journal,UUID.fromString(id),other,instant);
        }
        String filter = "?from=2026-12-02&to=2026-12-02&actorUid=" + other;
        var rows = read(mvc.perform(get(history + filter).requestAttr(REQUEST_ATTRIBUTE,access))).get("items");
        assertEquals(2, rows.size());
        assertEquals("2026-12-01T19:00:00Z",rows.at("/1/occurredAt").asString());
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(export("xlsx",filter)))) {
            assertEquals("2026-12-02T00:00+05:00",book.getSheetAt(0).getRow(3).getCell(1).getStringCellValue());
        }
        try (var pdf = Loader.loadPDF(export("pdf",filter))) {
            assertEquals(2,pdf.getNumberOfPages());
            assertTrue(new PDFTextStripper().getText(pdf).contains("2026-12-02T00:00+05:00"));
        }
    }


    @Test
    void scheduleDoesNotFabricateRowsOrPreventAnEarlyEntryAndReplay() throws Exception {
        mvc.perform(put("/api/v1/journals/" + journal)
            .requestAttr(REQUEST_ATTRIBUTE, colleague).contentType("application/json").content("""
                {"name":"Weekly","version":0,"startDate":"2099-12-01",
                 "schedule":{"frequency":"weekly","weekdays":[1,3],"interval":1}}
                """)).andExpect(status().isOk());
        assertTrue(read(mvc.perform(get(history).requestAttr(REQUEST_ATTRIBUTE, access))).get("items").isEmpty());
        String request = body("\"text\":\"Count\",\"now\":true", "later");
        var first = read(send("same", request).andExpect(status().isCreated()));
        assertEquals(first, read(send("same", request).andExpect(status().isCreated())));
        send("same", request.replace("Count", "Other")).andExpect(status().isConflict());
        assertEquals(2, read(mvc.perform(get(history).requestAttr(REQUEST_ATTRIBUTE, access))).get("items").size());
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(export("xlsx", "?eventType=entry_created")))) {
            assertEquals(2, book.getSheetAt(0).getLastRowNum());
        }
        try (var pdf = Loader.loadPDF(export("pdf", "?eventType=entry_created"))) {
            assertTrue(new PDFTextStripper().getText(pdf).contains("Count"));
        }
    }

    @Test
    void imageCorrectionArchivesTheBytesAndStopsAtTheFirstSignature() throws Exception {
        var field = fields.get("photo");
        var original = image("png", 0);
        var replacement = image("png", 0xff0000);
        var row = read(upload(access, "original", body("", "text", "now"),
            new MockMultipartFile(field, "old.png", "image/png", original)).andExpect(status().isCreated()));
        String id = row.get("id").asString();
        for (int version = 0; version <= 1; version++) {
            var change = "{\"version\":" + version + ",\"reason\":\"Updated photo\",\"values\":{}}";
            var result = mvc.perform(multipart(HttpMethod.PATCH, url + "/" + id)
                .file("entry", change.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .file(new MockMultipartFile(field, "new.png", "image/png", replacement))
                .requestAttr(REQUEST_ATTRIBUTE, colleague));
            if (version == 0) {
                result.andExpect(status().isOk());
                confirm(id, colleague, "sign").andExpect(status().isOk());
            } else {
                result.andExpect(status().isConflict());
            }
        }
        assertArrayEquals(original, sql.queryForObject(
            "select content from attachment_revision where organization_id=?", byte[].class, org));
        assertArrayEquals(replacement, mvc.perform(get(cell(id, "photo") + "/image")
            .requestAttr(REQUEST_ATTRIBUTE, access)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }
}
