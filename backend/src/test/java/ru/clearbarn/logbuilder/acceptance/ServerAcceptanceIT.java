package ru.clearbarn.logbuilder.acceptance;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.ByteArrayInputStream;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import javax.net.ssl.SSLContext;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.clearbarn.logbuilder.acceptance.TestIdentityProvider.User;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class ServerAcceptanceIT {
    private static final Logger LOG = LoggerFactory.getLogger(ServerAcceptanceIT.class);
    private static final String TEMPLATES = "/api/v1/templates";
    private static final String JOURNALS = "/api/v1/journals";
    private static final User OWNER = new User(42, UUID.randomUUID(), "owner", "Мария Романова");
    private static final User MANAGER = new User(42, UUID.randomUUID(), "manager", "Ирина Смирнова");
    private static final User EMPLOYEE = new User(42, UUID.randomUUID(), "employee", "Иван Орлов");
    private static final User OUTSIDER = new User(43, UUID.randomUUID(), "manager", "Анна Белова");
    private static final JsonMapper JSON = new JsonMapper();

    @TempDir Path work;

    @Test
    void signedJournalSurvivesRestartOfApplicationAndPostgres() throws Exception {
        var store = work.resolve("test.p12");
        var tls = AcceptanceServer.createTls(store);
        try (var provider = new TestIdentityProvider(tls)) {
            Snapshot expected;
            try (var db = startDatabase(); var app = new AcceptanceServer(store, tls, db, provider)) {
                LOG.info("First start. Creating the journal through HTTPS");
                var sql = new JdbcTemplate(db.getPostgresDatabase());
                seedDirectory(sql, provider.issuer);
                try (var manager = new Session(app, tls, provider, MANAGER);
                     var employee = new Session(app, tls, provider, EMPLOYEE);
                     var outsider = new Session(app, tls, provider, OUTSIDER)) {
                    expected = exercise(manager, employee, outsider);
                    verifyAudit(sql, expected);
                }
            }

            // New database process, new application JVM and fresh sessions. No reseeding.
            LOG.info("Application and PostgreSQL stopped. Restarting with the same data directory");
            try (var db = startDatabase(); var app = new AcceptanceServer(store, tls, db, provider);
                 var manager = new Session(app, tls, provider, MANAGER);
                 var employee = new Session(app, tls, provider, EMPLOYEE);
                 var outsider = new Session(app, tls, provider, OUTSIDER)) {
                assertEquals(expected.template(), manager.get(expected.templateUrl(), 200));
                assertEquals(expected.journal(), manager.get(expected.journalUrl(), 200));
                assertEquals(expected.entry(), employee.get(expected.entryUrl(), 200));
                assertEquals(expected.entry(), employee.post(expected.journalUrl() + "/entries", expected.body(),
                    201, "entry-retry"));
                var confirm = expected.entryUrl() + "/cells/" + expected.journal().at("/columns/1/id").asString()
                    + "/confirm";
                assertEquals(expected.entry(), manager.post(confirm, null, 200, "signature-retry"));
                var page = manager.get(expected.journalUrl() + "/entries", 200).get("items");
                assertEquals(1, page.size());
                assertEquals(expected.entry(), page.get(0));
                assertTrue(manager.get(JOURNALS, 200).get("items").isEmpty());
                assertEquals(expected.journal().get("journal"), manager.get(JOURNALS + "?includeArchived=true", 200)
                    .at("/items/0"));
                outsider.get(expected.entryUrl(), 404);
                employee.archive(expected.journalUrl(), expected.journal().at("/journal/version").asLong(), 403);
                manager.post(expected.journalUrl() + "/entries", expected.body(), 409);
                verifyAudit(new JdbcTemplate(db.getPostgresDatabase()), expected);
                LOG.info("Template, archived journal, signed entry and audit verified after restart");
            }
        }
    }


    @Test
    void pilotLifecycleAndOptionalBackupRoundTrip() throws Exception {
        var store = work.resolve("pilot.p12");
        var tls = AcceptanceServer.createTls(store);
        try (var provider = new TestIdentityProvider(tls); var source = EmbeddedPostgres.start()) {
            Pilot expected;
            var sql = new JdbcTemplate(source.getPostgresDatabase());
            try (var app = new AcceptanceServer(store, tls, source, provider)) {
                seedDirectory(sql, provider.issuer);
                try (var manager = new Session(app, tls, provider, MANAGER);
                     var employee = new Session(app, tls, provider, EMPLOYEE);
                     var owner = new Session(app, tls, provider, OWNER);
                     var outsider = new Session(app, tls, provider, OUTSIDER)) {
                    expected = pilot(manager, employee, owner, outsider);
                }
            }
            String bin = System.getenv("PG_BIN");
            if (bin == null || bin.isBlank()) {
                LOG.info("Set PG_BIN to run the PostgreSQL dump and restore check");
                return;
            }
            try (var target = EmbeddedPostgres.start()) {
                PostgresBackup.verify(Path.of(bin), work, source, target);
                try (var app = new AcceptanceServer(store, tls, target, provider);
                     var employee = new Session(app, tls, provider, EMPLOYEE)) {
                    String path = expected.path();
                    assertEquals(expected.journal(), employee.get(path, 200));
                    assertEquals(expected.entry(), employee.get(path + "/entries", 200).at("/items/0"));
                    assertEquals(expected.events(), employee.get(path + "/history", 200));
                    verifyExports(employee, path);
                    LOG.info("Restored pilot journal, signatures, history and both exports verified");
                }
            }
        }
    }

    private record Pilot(String path, JsonNode journal, JsonNode entry, JsonNode events) {}

    private Pilot pilot(Session manager, Session employee, Session owner, Session outsider) throws Exception {
        String zone = "/api/v1/directory/locations/101/time-zone";
        String setting = "{\"timeZone\":\"Asia/Yekaterinburg\"}";
        manager.change("PUT", zone, setting, 403);
        owner.change("PUT", zone, setting, 200);
        assertEquals("Asia/Yekaterinburg", employee.get(zone, 200).get("timeZone").asString());
        var edition = manager.get(TEMPLATES + "/system", 200).get(0);
        var demo = owner.post(JOURNALS, """
            {"name":"Наблюдения","systemTemplateId":"%s","templateVersion":%d,"locationId":101}
            """.formatted(edition.get("id").asString(), edition.get("version").asLong()), 201);
        assertEquals(edition.get("columns").size(), demo.get("columns").size());
        var template = manager.post(TEMPLATES, """
            {"name":"Осмотр","columns":[
              {"type":"comment","name":"Замечания","required":true},
              {"type":"select","name":"Категория","required":true,"options":["А","Б"]},
              {"type":"checkbox","name":"Повторный","required":false},
              {"type":"confirmation","name":"Проверил","required":true,
               "confirmationRule":"manager","confirmationTiming":"deferred"}]}
            """, 201);
        String templateId = template.at("/template/id").asString();
        var card = manager.post(JOURNALS, """
            {"name":"Пилот","templateId":"%s","templateVersion":%d,"locationId":101}
            """.formatted(templateId, template.at("/template/version").asLong()), 201);
        manager.archive(TEMPLATES + "/" + templateId, template.at("/template/version").asLong(), 204);
        String path = JOURNALS + "/" + card.at("/journal/id").asString();
        String text = card.at("/columns/0/id").asString();
        String body = """
            {"schemaVersion":%d,"values":{"%s":"Первое","%s":"Б","%s":false}}
            """.formatted(card.at("/journal/templateVersion").asLong(), text, card.at("/columns/1/id").asString(),
                card.at("/columns/2/id").asString());
        var row = employee.post(path + "/entries", body, 201, "pilot");
        String url = path + "/entries/" + row.get("id").asString();
        String correction = """
            {"version":0,"reason":"Уточнение","values":{"%s":"Повторное"}}
            """.formatted(text);
        owner.change("PATCH", url, correction, 403);
        employee.change("PATCH", url, correction, 403);
        manager.change("PATCH", url, correction, 200);
        manager.change("PATCH", url, correction, 409);
        var signed = manager.post(url + "/cells/" + card.at("/columns/3/id").asString() + "/confirm", null, 200);
        assertEquals("Повторное", signed.get("values").get(text).asString());
        assertEquals(signed, employee.post(path + "/entries", body, 201, "pilot"));
        manager.post(path + "/complete", "{\"version\":0}", 200);
        manager.post(path + "/resume", "{\"version\":1}", 200);
        manager.archive(path, 2, 204);
        var restored = manager.post(path + "/restore", "{\"version\":3}", 200);
        assertEquals(card.get("columns"), restored.get("columns"));
        assertEquals("active", restored.at("/journal/status").asString());
        outsider.get(path + "/history", 404);
        var events = employee.get(path + "/history", 200);
        assertEquals(3, events.get("items").size());
        assertEquals("Первое", employee.get(path + "/history?eventType=entry_corrected", 200)
            .at("/items/0/before/values/" + text).asString());
        verifyExports(employee, path);
        return new Pilot(path, restored, signed, events);
    }

    private void verifyExports(Session session, String path) throws Exception {
        String export = path + "/history/export.";
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(session.download(export + "xlsx")))) {
            var sheet = book.getSheetAt(0);
            assertEquals(4, sheet.getLastRowNum());
            for (int i = 2; i <= 4; i++) {
                assertEquals("Повторное", sheet.getRow(i).getCell(5).getStringCellValue());
            }
        }
        try (var pdf = Loader.loadPDF(session.download(export + "pdf?eventType=entry_created"))) {
            var text = new PDFTextStripper().getText(pdf);
            assertTrue(text.contains("Повторное"));
            assertFalse(text.contains("Первое"));
        }
    }

    private EmbeddedPostgres startDatabase() throws Exception {
        return EmbeddedPostgres.builder().setDataDirectory(work.resolve("postgres")).setCleanDataDirectory(false).start();
    }

    private void seedDirectory(JdbcTemplate sql, String issuer) {
        for (long org : List.of(42L, 43L)) {
            sql.update("insert into organization(id, issuer) values (?,?)", org, issuer);
            sql.update("insert into directory_location(organization_id,location_id,status) values (?,101,'active')", org);
        }
        for (var user : List.of(MANAGER, EMPLOYEE, OUTSIDER, OWNER)) {
            sql.update("""
                insert into directory_member(organization_id,member_uid,status,role,full_name,primary_location_id)
                values (?,?,'active',?,?,101)
                """, user.organization(), user.uid(), user.role(), user.name());
            sql.update("insert into directory_active_member_location values (?,?,101)", user.organization(), user.uid());
        }
    }

    private record Snapshot(JsonNode template, JsonNode journal, JsonNode entry, String body) {
        String templateUrl() { return TEMPLATES + "/" + template.at("/template/id").asString(); }
        String journalUrl() { return JOURNALS + "/" + journal.at("/journal/id").asString(); }
        String entryUrl() { return journalUrl() + "/entries/" + entry.get("id").asString(); }
    }

    private Snapshot exercise(Session manager, Session employee, Session outsider) throws Exception {
        String definition = """
            {"name":"Осмотр оборудования","columns":[
              {"type":"text","name":"Результат","required":true},
              {"type":"confirmation","name":"Проверил","required":true,
               "confirmationRule":"manager","confirmationTiming":"deferred"}]}
            """;
        employee.post(TEMPLATES, definition, 403);
        var template = manager.post(TEMPLATES, definition, 201);
        var templateId = template.at("/template/id").asString();
        assertEquals(template, manager.get(TEMPLATES + "/" + templateId, 200));
        outsider.get(TEMPLATES + "/" + templateId, 404);
        var journal = manager.post(JOURNALS, """
            {"name":"Осмотр линии № 1","templateId":"%s","templateVersion":%d,"locationId":101}
            """.formatted(templateId, template.at("/template/version").asLong()), 201);
        assertEquals("active", journal.at("/journal/status").asString());
        String url = JOURNALS + "/" + journal.at("/journal/id").asString();
        long version = journal.at("/journal/version").asLong();
        String text = journal.at("/columns/0/id").asString();
        String signature = journal.at("/columns/1/id").asString();
        String body = """
            {"schemaVersion":%d,"values":{"%s":"Исправно"}}
            """.formatted(journal.at("/journal/templateVersion").asLong(), text);
        var entry = employee.post(url + "/entries", body, 201, "entry-retry");
        assertEquals(1, entry.get("number").asLong());
        assertEquals(EMPLOYEE.uid().toString(), entry.get("authorUid").asString());
        assertEquals("Исправно", entry.get("values").get(text).asString());
        assertEquals("pending", entry.get("states").get(signature).asString());
        String entryUrl = url + "/entries/" + entry.get("id").asString();
        String confirm = entryUrl + "/cells/" + signature + "/confirm";

        outsider.get(url, 404);
        outsider.get(entryUrl, 404);
        outsider.post(url + "/entries", body, 404);
        outsider.post(confirm, null, 404);
        outsider.archive(url, version, 404);
        employee.post(confirm, null, 403);
        manager.archive(url, version, 409);
        assertEquals(entry, manager.get(entryUrl, 200));

        var signed = manager.post(confirm, null, 200, "signature-retry");
        assertEquals(entry.get("id"), signed.get("id"));
        assertEquals(entry.get("authorUid"), signed.get("authorUid"));
        assertEquals("Исправно", signed.get("values").get(text).asString());
        assertEquals("filled", signed.get("states").get(signature).asString());
        var signer = signed.get("values").get(signature);
        assertEquals(MANAGER.uid().toString(), signer.get("confirmerUid").asString());
        assertEquals(MANAGER.name(), signer.get("fullName").asString());
        assertEquals("manager", signer.get("role").asString());
        assertTrue(signer.get("confirmedAt").isString());
        assertEquals(signed, employee.get(entryUrl, 200));
        manager.post(confirm, null, 409);
        employee.archive(url, version, 403);
        manager.archive(url, version, 204);
        var archived = manager.get(url, 200);
        assertEquals("archived", archived.at("/journal/status").asString());
        assertEquals(version + 1, archived.at("/journal/version").asLong());
        assertEquals(journal.get("columns"), archived.get("columns"));
        assertEquals(signed, manager.get(entryUrl, 200));
        return new Snapshot(template, archived, signed, body);
    }

    private void verifyAudit(JdbcTemplate sql, Snapshot expected) {
        assertEquals(List.of("entry_confirmed", "entry_created", "journal_archived", "journal_created", "template_created"),
            sql.queryForList("""
                select event_type from audit_event where organization_id=42 and template_id=?::uuid order by event_type
                """, String.class, expected.template().at("/template/id").asString()));
        assertEquals(5, sql.queryForObject("select count(*) from audit_event", Integer.class));
    }

    private static final class Session implements AutoCloseable {
        private final HttpClient client;
        private final URI base;
        private final User user;
        private final String csrf;

        Session(AcceptanceServer app, SSLContext tls, TestIdentityProvider provider, User user) throws Exception {
            base = app.base;
            this.user = user;
            client = HttpClient.newBuilder().sslContext(tls).cookieHandler(new CookieManager()).build();
            try {
                var login = redirect(base.resolve("/auth/clearbarn/login?returnTo=/journals"));
                assertEquals(base.resolve("/journals"), redirect(provider.authorize(login, base, user)));
                var session = get("/api/v1/session", 200);
                assertEquals(user.uid().toString(), session.get("memberUid").asString());
                assertEquals(user.organization(), session.get("organizationId").asLong());
                assertEquals(user.role(), session.get("role").asString());
                csrf = session.get("csrfToken").asString();
            } catch (Exception | AssertionError failure) {
                client.close();
                throw failure;
            }
        }

        private URI redirect(URI uri) throws Exception {
            var response = client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).build(),
                HttpResponse.BodyHandlers.discarding());
            assertEquals(303, response.statusCode(), uri.getPath());
            return uri.resolve(response.headers().firstValue("Location").orElseThrow());
        }

        JsonNode get(String path, int status) throws Exception {
            return send(HttpRequest.newBuilder(base.resolve(path)), status);
        }

        JsonNode post(String path, String body, int status) throws Exception {
            return post(path, body, status, path.endsWith("/entries") ? UUID.randomUUID().toString() : null);
        }

        JsonNode post(String path, String body, int status, String key) throws Exception {
            var request = HttpRequest.newBuilder(base.resolve(path)).header("X-CSRF-Token", csrf);
            if (key != null) request.header("Idempotency-Key", key);
            if (body != null) request.header("Content-Type", "application/json");
            return send(request.POST(body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)), status);
        }

        JsonNode change(String method, String path, String body, int status) throws Exception {
            return send(HttpRequest.newBuilder(base.resolve(path)).header("X-CSRF-Token", csrf)
                .header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body)), status);
        }

        byte[] download(String path) throws Exception {
            var response = client.send(HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, response.statusCode());
            return response.body();
        }

        void archive(String path, long version, int status) throws Exception {
            send(HttpRequest.newBuilder(base.resolve(path + "?version=" + version))
                .header("X-CSRF-Token", csrf).DELETE(), status);
        }

        private JsonNode send(HttpRequest.Builder builder, int status) throws Exception {
            var request = builder.timeout(Duration.ofSeconds(15)).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            LOG.info("org={} role={} {} {} -> {}", user.organization(), user.role(), request.method(),
                request.uri().getPath(), response.statusCode());
            assertEquals(status, response.statusCode(), () -> request.method() + " " + request.uri().getPath());
            return response.body().isBlank() ? null : JSON.readTree(response.body());
        }

        @Override public void close() {
            client.close();
        }
    }
}
