package ru.clearbarn.logbuilder.directory;

import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class DirectoryClientTests {
    static final String ORIGIN = "https://admin.clear-barn.online";
    static final String API = ORIGIN + "/api/v1/external";
    private MockRestServiceServer server;
    private DirectoryClient client;

    static DirectoryProperties properties(long organization) {
        var properties = new DirectoryProperties();
        properties.setBaseUrl(URI.create(ORIGIN));
        properties.setOrganizationId(organization);
        properties.setIssuer("https://id.clear-barn.online");
        properties.setClientId("00000000-0000-4000-8000-000000000007");
        properties.setClientSecret("TEST-ONLY-SECRET");
        return properties;
    }

    @BeforeEach
    void setup() {
        var builder = RestClient.builder().baseUrl(ORIGIN);
        server = MockRestServiceServer.bindTo(builder).build();
        client = new DirectoryClient(properties(1), JsonMapper.builder().build(), builder.build());
    }

    static String token(String value) {
        return """
            {"data":{"access_token":"%s","token_type":"bearer","expires_in":1800,"scope":"directory:read"}}
            """.formatted(value);
    }

    static String snapshot(String data, String delta) {
        return """
            {"data":%s,"page":{"limit":100,"has_more":false,"next_cursor":null},"delta_cursor":"%s"}
            """.formatted(data, delta);
    }

    @Test
    void exchangesJsonCredentialsAndReusesTokenAcrossIndependentSnapshots() {
        server.expect(requestTo(API + "/auth/token"))
            .andExpect(method(org.springframework.http.HttpMethod.POST))
            .andExpect(content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(content().json("""
                {"client_id":"00000000-0000-4000-8000-000000000007","client_secret":"TEST-ONLY-SECRET"}
                """))
            .andRespond(withSuccess(token("test-access"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(org.hamcrest.Matchers.startsWith(API + "/directory/locations?")))
            .andExpect(queryParam("include_inactive", "true")).andExpect(queryParam("limit", "100"))
            .andExpect(header("Authorization", "Bearer test-access"))
            .andRespond(withSuccess(snapshot("[]", "locations-delta"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(org.hamcrest.Matchers.startsWith(API + "/directory/members?")))
            .andExpect(header("Authorization", "Bearer test-access"))
            .andRespond(withSuccess(snapshot("[]", "members-delta"), MediaType.APPLICATION_JSON));
        assertEquals("locations-delta", client.snapshot("locations").cursor());
        assertEquals("members-delta", client.snapshot("members").cursor());
        server.verify();
    }

    @Test
    void loadsAllPagesAndEncodesOpaqueCursorWithoutChangingTheSubscription() {
        server.expect(requestTo(API + "/auth/token"))
            .andRespond(withSuccess(token("access"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(org.hamcrest.Matchers.startsWith(API + "/directory/members?")))
            .andRespond(withSuccess("""
                {"data":[{"id":1}],"page":{"has_more":true,"next_cursor":"next+/=&"},"delta_cursor":"delta"}
                """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(API + "/directory/members?page_cursor=next%2B%2F%3D%26"))
            .andRespond(withSuccess(snapshot("[{\"id\":2}]", "delta"), MediaType.APPLICATION_JSON));
        assertEquals(2, client.snapshot("members").rows().size());
        server.verify();
    }

    @Test
    void refreshesAfter401OnlyOnce() {
        for (int attempt = 0; attempt < 2; attempt++) {
            server.expect(requestTo(API + "/auth/token"))
                .andRespond(withSuccess(token("access-" + attempt), MediaType.APPLICATION_JSON));
            server.expect(requestTo(API + "/directory/changes?cursor=delta"))
                .andExpect(header("Authorization", "Bearer access-" + attempt))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        }
        assertEquals(401, assertThrows(DirectoryException.class, () -> client.changes("delta")).status());
        server.verify();
    }

    @Test
    void successfullyRetriesAfterRefreshingRevokedToken() {
        server.expect(requestTo(API + "/auth/token"))
            .andRespond(withSuccess(token("old"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(API + "/directory/changes?cursor=delta"))
            .andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        server.expect(requestTo(API + "/auth/token"))
            .andRespond(withSuccess(token("new"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(API + "/directory/changes?cursor=delta"))
            .andExpect(header("Authorization", "Bearer new"))
            .andRespond(withSuccess("{\"data\":[],\"next_cursor\":\"new-delta\",\"has_more\":false}", MediaType.APPLICATION_JSON));
        assertEquals("new-delta", client.changes("delta").cursor());
        server.verify();
    }

    @Test
    void honorsRetryAfterWithoutRetryingExchangeOrExposingResponseBody() {
        server.expect(requestTo(API + "/auth/token"))
            .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", "120")
                .body("TEST-ONLY-SECRET private response"));
        var error = assertThrows(DirectoryException.class, () -> client.snapshot("members"));
        assertEquals(Duration.ofSeconds(120), error.retryAfter());
        assertFalse(error.toString().contains("TEST-ONLY-SECRET"));
        assertNull(error.getCause());
        server.verify();
    }

    @Test
    void refusesForbiddenAndRedirectResponsesWithoutFollowingThem() {
        server.expect(requestTo(API + "/auth/token"))
            .andRespond(withStatus(HttpStatus.FOUND).header("Location", "https://untrusted.example"));
        assertEquals(302, assertThrows(DirectoryException.class, () -> client.snapshot("members")).status());
        server.verify();
        server.reset();
        server.expect(requestTo(API + "/auth/token"))
            .andRespond(withStatus(HttpStatus.FORBIDDEN));
        assertEquals(403, assertThrows(DirectoryException.class, () -> client.snapshot("members")).status());
        server.verify();
    }

    @Test
    void rejectsChangingSnapshotAndRepeatedPageCursor() {
        server.expect(requestTo(API + "/auth/token"))
            .andRespond(withSuccess(token("access"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(org.hamcrest.Matchers.startsWith(API + "/directory/members?")))
            .andRespond(withSuccess("""
                {"data":[],"page":{"has_more":true,"next_cursor":"next"},"delta_cursor":"delta"}
                """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(API + "/directory/members?page_cursor=next"))
            .andRespond(withSuccess("""
                {"data":[],"page":{"has_more":true,"next_cursor":"next"},"delta_cursor":"delta"}
                """, MediaType.APPLICATION_JSON));
        assertThrows(DirectoryException.class, () -> client.snapshot("members"));
        server.verify();
        server.reset();
        server.expect(requestTo(org.hamcrest.Matchers.startsWith(API + "/directory/members?")))
            .andRespond(withSuccess("""
                {"data":[],"page":{"has_more":true,"next_cursor":"next"},"delta_cursor":"first"}
                """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(API + "/directory/members?page_cursor=next"))
            .andRespond(withSuccess(snapshot("[]", "other-snapshot"), MediaType.APPLICATION_JSON));
        assertThrows(DirectoryException.class, () -> client.snapshot("members"));
        server.verify();
    }

    @Test
    void rejectsTokenWithWrongScope() {
        server.expect(requestTo(API + "/auth/token"))
            .andRespond(withSuccess(token("access").replace("directory:read", "other:read"), MediaType.APPLICATION_JSON));
        assertThrows(DirectoryException.class, () -> client.snapshot("members"));
        server.verify();
    }

    @Test
    void requiresHttpsOriginWithoutEmbeddedCredentialsAndCompleteConfiguration() {
        var properties = properties(1);
        for (String url : new String[]{"http://admin.clear-barn.online", "https://user:secret@example.com",
                "https://example.com/api", "https://example.com?secret=value", "https://example.com#fragment"}) {
            properties.setBaseUrl(URI.create(url));
            assertThrows(IllegalArgumentException.class, properties::validate);
        }
        properties.setBaseUrl(URI.create(ORIGIN));
        properties.setClientSecret("");
        assertThrows(IllegalArgumentException.class, properties::validate);
    }
}
