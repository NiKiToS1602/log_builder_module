package ru.clearbarn.logbuilder.access;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.oauth2.sdk.pkce.CodeChallenge;
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod;
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier;
import com.nimbusds.oauth2.sdk.util.URLUtils;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "clearbarn.directory.enabled=false", "clearbarn.directory.local-preview.enabled=false",
    "clearbarn.oidc.enabled=true", "clearbarn.oidc.issuer=https://id.test",
    "clearbarn.oidc.client-id=00000000-0000-4000-8000-000000000002",
    "clearbarn.oidc.client-secret=test-only", "clearbarn.oidc.redirect-uri=https://logs.test/auth/clearbarn/callback?app=logs"
})
@AutoConfigureMockMvc
@Import(SignInTests.Fixture.class)
class SignInTests {
    private static final String CLIENT = "00000000-0000-4000-8000-000000000002";
    private static final String USER = "00000000-0000-4000-8000-000000000008";
    private static final String LOGIN = "/auth/clearbarn/login";
    private static final String CALLBACK = OidcSettings.CALLBACK;
    private static final String SESSION = "/api/v1/session";
    private static final String JOURNALS = "/api/v1/journals";
    private static final String CSRF = "X-CSRF-Token";

    @TestConfiguration
    static class Fixture {
        @Bean(destroyMethod = "close")
        EmbeddedPostgres postgres() throws java.io.IOException { return EmbeddedPostgres.start(); }

        @Bean
        javax.sql.DataSource dataSource(EmbeddedPostgres postgres) { return postgres.getPostgresDatabase(); }

        final RestClient.Builder builder = RestClient.builder();
        final MockRestServiceServer provider = MockRestServiceServer.bindTo(builder).build();

        @Bean @Primary
        ClearBarnClient mockTransport(OidcSettings settings, JsonMapper mapper) {
            return new ClearBarnClient(settings, builder.build(), mapper);
        }
    }

    @Autowired Fixture fixture;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate sql;
    @Autowired JsonMapper mapper;
    @LocalServerPort int port;
    private final MockHttpSession session = new MockHttpSession();
    private String challenge;
    private String idToken;
    private String keys;
    private int checks;
    private HttpStatus providerStatus = HttpStatus.OK;
    private String context = """
        {"active":true,"client_id":"%s","sub":"%s","exp":%d,"scope":"openid",
         "organization_id":42,"role":"manager","location_scope":"assigned_locations","allowed_location_ids":[101]}
        """.formatted(CLIENT, USER, Instant.now().plusSeconds(1800).getEpochSecond());

    @BeforeEach
    void setup() {
        sql.update("insert into organization(id, issuer) values (42,'https://id.test') on conflict do nothing");
        fixture.provider.reset();
        fixture.provider.expect(ExpectedCount.manyTimes(), anything()).andRespond(request -> {
            String path = request.getURI().getPath();
            assertEquals("id.test", request.getURI().getHost());
            if (path.equals("/.well-known/openid-configuration")) return response("""
                {"issuer":"https://id.test","authorization_endpoint":"https://id.test/authorize",
                "token_endpoint":"https://id.test/exchange","jwks_uri":"https://id.test/keys",
                "introspection_endpoint":"https://id.test/check"}
                """, HttpStatus.OK);
            if (path.equals("/keys")) return response(keys, HttpStatus.OK);
            assertEquals("Basic " + Base64.getEncoder().encodeToString((CLIENT + ":test-only").getBytes(StandardCharsets.UTF_8)),
                request.getHeaders().getFirst("Authorization"));
            var form = URLUtils.parseParameters(((MockClientHttpRequest) request).getBodyAsString());
            if (path.equals("/exchange")) {
                assertEquals(List.of("authorization_code"), form.get("grant_type"));
                assertEquals(List.of("abc+123"), form.get("code"));
                assertEquals(List.of("https://logs.test/auth/clearbarn/callback?app=logs"), form.get("redirect_uri"));
                assertEquals(challenge, CodeChallenge.compute(CodeChallengeMethod.S256,
                    new CodeVerifier(form.get("code_verifier").getFirst())).getValue());
                return response("""
                    {"token_type":"Bearer","scope":"openid","access_token":"opaque+token","expires_in":3600,"id_token":"%s"}
                    """.formatted(idToken), HttpStatus.OK);
            }
            assertEquals("/check", path);
            assertEquals(List.of("opaque+token"), form.get("token"));
            checks++;
            return response(context, providerStatus);
        });
    }

    private MockClientHttpResponse response(String body, HttpStatus status) {
        return new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), status);
    }

    private Map<String, List<String>> begin(String target) throws Exception {
        var result = mvc.perform(get(LOGIN).session(session).param("returnTo", target))
            .andExpect(status().isSeeOther()).andExpect(header().string("Cache-Control", "no-store")).andReturn();
        var uri = URI.create(result.getResponse().getHeader("Location"));
        assertEquals("https://id.test/authorize", uri.resolve("/authorize").toString());
        assertEquals("/authorize", uri.getPath());
        var params = URLUtils.parseParameters(uri.getRawQuery());
        assertEquals(List.of("code"), params.get("response_type"));
        assertEquals(List.of("openid"), params.get("scope"));
        assertEquals(List.of("S256"), params.get("code_challenge_method"));
        assertFalse(params.containsKey("organization_id"));
        assertFalse(params.containsKey("code_verifier"));
        return params;
    }

    private String sign(Map<String, List<String>> params, String audience, String nonce, long ttl) throws Exception {
        challenge = params.get("code_challenge").getFirst();
        var key = new RSAKeyGenerator(2048).keyID("test").generate();
        keys = new JWKSet(key.toPublicJWK()).toString();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test").build(),
            new JWTClaimsSet.Builder().issuer("https://id.test").subject(USER).audience(audience)
                .issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(ttl)))
                .claim("nonce", nonce == null ? params.get("nonce").getFirst() : nonce).build());
        jwt.sign(new RSASSASigner(key));
        idToken = jwt.serialize();
        return params.get("state").getFirst();
    }

    private void login() throws Exception {
        String before = session.getId();
        String state = sign(begin("/journals"), CLIENT, null, 300);
        mvc.perform(get(CALLBACK).session(session).param("state", state).param("code", "abc+123"))
            .andExpect(status().isSeeOther()).andExpect(redirectedUrl("/journals"));
        assertNotEquals(before, session.getId());
        assertEquals(1, checks);
        assertTrue(session.getMaxInactiveInterval() <= 1800);
    }

    private String csrf() throws Exception {
        var result = mvc.perform(get(SESSION).session(session)).andExpect(status().isOk())
            .andExpect(jsonPath("$.organizationId").value(42)).andExpect(jsonPath("$.role").value("manager"))
            .andExpect(jsonPath("$.memberUid").value(USER)).andExpect(jsonPath("$.allowedLocationIds[0]").value(101))
            .andExpect(jsonPath("$.token").doesNotExist()).andReturn();
        assertFalse(result.getResponse().getContentAsString().contains("opaque"));
        return mapper.readTree(result.getResponse().getContentAsString()).get("csrfToken").asString();
    }

    @Test
    void suppliesSecureCookieAndShipsBrowserClient() throws Exception {
        var client = HttpClient.newHttpClient();
        var base = URI.create("http://127.0.0.1:" + port);
        var response = client.send(HttpRequest.newBuilder(base.resolve(LOGIN)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(303, response.statusCode());
        String cookie = response.headers().firstValue("Set-Cookie").orElseThrow();
        for (String flag : List.of("__Host-LogBuilder=", "Path=/", "Secure", "HttpOnly", "SameSite=Lax")) {
            assertTrue(cookie.contains(flag), flag);
        }
        assertFalse(response.headers().firstValue("Location").orElseThrow().contains("jsessionid"));
        var page = client.send(HttpRequest.newBuilder(base.resolve("/journals")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("/signin.js"));
    }

    @Test
    void enforcesFreshAccessAndCsrfOnTemplateAndJournalWrites() throws Exception {
        sql.update("insert into directory_member(organization_id,member_uid,full_name,status) values (42,?,'Test','active')",
            UUID.fromString(USER));
        sql.update("insert into directory_location(organization_id,location_id,status) values (42,101,'active')");
        login();
        String csrf = csrf();
        String templatePayload = """
            {"name":"T","columns":[{"name":"Text","type":"text","required":false},
                {"name":"Photo","type":"image","required":false},
                {"name":"Review","type":"confirmation","required":true,
                 "confirmationRule":"manager","confirmationTiming":"deferred"}]}
            """;
        mvc.perform(post("/api/v1/templates").session(session).contentType("application/json").content(templatePayload))
            .andExpect(status().isForbidden());
        var created = mvc.perform(post("/api/v1/templates").session(session).header(CSRF, csrf)
                .contentType("application/json").content(templatePayload))
            .andExpect(status().isCreated()).andReturn();
        var template = mapper.readTree(created.getResponse().getContentAsByteArray()).at("/template/id").asString();
        String payload = """
            {"name":"Test","templateId":"%s","templateVersion":0,"locationId":101}
            """.formatted(template);
        mvc.perform(post(JOURNALS).session(session).contentType("application/json").content(payload))
            .andExpect(status().isForbidden());
        mvc.perform(put(JOURNALS + "/" + UUID.randomUUID()).session(session).header(CSRF, "wrong"))
            .andExpect(status().isForbidden());
        mvc.perform(delete(JOURNALS + "/" + UUID.randomUUID()).session(session)).andExpect(status().isForbidden());
        assertEquals(7, checks);
        assertEquals(0, sql.queryForObject("select count(*) from journal where organization_id=42", Integer.class));
        var result = mvc.perform(post(JOURNALS).session(session).contentType("application/json").content(payload).header(CSRF, csrf))
            .andExpect(status().isCreated()).andReturn();
        String url = result.getResponse().getHeader("Location");
        mvc.perform(get(url).session(session)).andExpect(status().isOk());
        String entries = url + "/entries";
        String row = """
            {"schemaVersion":0,"values":{}}
            """;
        mvc.perform(post(entries).session(session).header("Idempotency-Key", "save")
            .contentType("application/json").content(row)).andExpect(status().isForbidden());
        mvc.perform(post(entries).session(session).header("Idempotency-Key", "save").header(CSRF, csrf)
            .contentType("application/json").content(row))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.authorUid").value(USER));
        var columns = mapper.readTree(result.getResponse().getContentAsByteArray()).get("columns");
        var photo = columns.get(1).get("id").asString();
        var review = columns.get(2).get("id").asString();
        byte[] png = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
        var upload = multipart(entries).file("entry", row.getBytes(StandardCharsets.UTF_8))
            .file(new MockMultipartFile(photo, "image.png", "image/png", png))
            .session(session).header("Idempotency-Key", "upload");
        mvc.perform(upload).andExpect(status().isForbidden());
        var saved = mvc.perform(upload.header(CSRF, csrf)).andExpect(status().isCreated()).andReturn();
        String cells = saved.getResponse().getHeader("Location") + "/cells/";
        String confirm = cells + review + "/confirm";
        String image = cells + photo + "/image";
        mvc.perform(get(image).session(session)).andExpect(status().isOk()).andExpect(content().bytes(png));
        mvc.perform(post(confirm).session(session)).andExpect(status().isForbidden());
        providerStatus = HttpStatus.SERVICE_UNAVAILABLE;
        mvc.perform(get(image).session(session)).andExpect(status().isServiceUnavailable());
        mvc.perform(post(confirm).session(session).header(CSRF, csrf)).andExpect(status().isServiceUnavailable());
        mvc.perform(post(entries).session(session).header("Idempotency-Key", "offline").header(CSRF, csrf)
            .contentType("application/json").content(row)).andExpect(status().isServiceUnavailable());
        providerStatus = HttpStatus.OK;
        context = context.replace("manager", "employee");
        mvc.perform(post(confirm).session(session).header(CSRF, csrf)).andExpect(status().isForbidden());
        context = context.replace("employee", "manager");
        mvc.perform(post(confirm).session(session).header(CSRF, csrf)).andExpect(status().isOk())
            .andExpect(jsonPath("$.values['" + review + "'].confirmerUid").value(USER));
        context = context.replace("[101]", "[]").replace("manager", "employee");
        mvc.perform(get(image).session(session)).andExpect(status().isNotFound());
        mvc.perform(post(confirm).session(session).header(CSRF, csrf)).andExpect(status().isNotFound());
        mvc.perform(post(entries).session(session).header("Idempotency-Key", "save").header(CSRF, csrf)
            .contentType("application/json").content(row)).andExpect(status().isNotFound());
        mvc.perform(get(url).session(session)).andExpect(status().isNotFound());
        mvc.perform(get(JOURNALS).session(session)).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(post(JOURNALS).session(session).header(CSRF, csrf).contentType("application/json").content(payload))
            .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/directory").session(session)).andExpect(status().isForbidden());
        assertEquals(27, checks);
        assertEquals(List.of("entry_confirmed", "entry_created", "entry_created", "journal_created", "template_created"),
            sql.queryForList("""
                select event_type from audit_event where organization_id=42 and template_id=?::uuid
                and actor_uid=?::uuid and actor_role_snapshot='manager' order by event_type
                """, String.class, template, USER));
    }

    @Test
    void pendingAttemptsAreBoundSingleUseAndRejectProviderErrors() throws Exception {
        var first = begin("//other.test");
        String second = begin("/locations").get("state").getFirst();
        mvc.perform(get(CALLBACK).param("state", second).param("code", "abc+123")).andExpect(status().isUnauthorized());
        mvc.perform(get(CALLBACK).session(session).param("state", second).param("error", "access_denied"))
            .andExpect(status().isForbidden());
        mvc.perform(get(CALLBACK).session(session).param("state", second).param("code", "abc+123"))
            .andExpect(status().isUnauthorized());
        String state = sign(first, CLIENT, null, 300);
        mvc.perform(get(CALLBACK).session(session).param("state", state).param("code", "abc+123"))
            .andExpect(redirectedUrl("/"));
        mvc.perform(get(CALLBACK).session(session).param("state", state).param("code", "abc+123"))
            .andExpect(status().isUnauthorized());
        assertEquals(1, checks);
    }

    @Test
    void rejectsWrongNonceAudienceExpiryAndSignatureBeforeIntrospection() throws Exception {
        for (int i = 0; i < 4; i++) {
            String state = sign(begin("/"), i == 0 ? "different" : CLIENT, i == 1 ? "incorrect" : null, i == 2 ? -60 : 300);
            if (i == 3) keys = new JWKSet(new RSAKeyGenerator(2048).keyID("test").generate().toPublicJWK()).toString();
            mvc.perform(get(CALLBACK).session(session).param("state", state).param("code", "abc+123"))
                .andExpect(status().isUnauthorized());
            assertNull(session.getAttribute(SessionAccess.LOGIN));
        }
        assertEquals(0, checks);
    }

    @Test
    void failsClosedDuringOutageThenInvalidatesOnRevocation() throws Exception {
        mvc.perform(get(SESSION).header("Authorization", "Bearer placeholder")).andExpect(status().isUnauthorized());
        login();
        providerStatus = HttpStatus.SERVICE_UNAVAILABLE;
        mvc.perform(get(JOURNALS).session(session)).andExpect(status().isServiceUnavailable());
        providerStatus = HttpStatus.UNAUTHORIZED;
        mvc.perform(get(SESSION).session(session)).andExpect(status().isServiceUnavailable());
        providerStatus = HttpStatus.OK;
        context = context.replace("[101]", "[1.2]");
        mvc.perform(get(SESSION).session(session)).andExpect(status().isServiceUnavailable());
        context = "{\"active\":false}";
        mvc.perform(get(SESSION).session(session)).andExpect(status().isUnauthorized())
            .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("Max-Age=0")));
        assertTrue(session.isInvalid());
    }

    @Test
    void changingTenantEndsSession() throws Exception {
        login();
        context = context.replace("\"organization_id\":42", "\"organization_id\":43");
        mvc.perform(get(JOURNALS).session(session)).andExpect(status().isUnauthorized());
        assertTrue(session.isInvalid());
    }

    @Test
    void rejectsExpiredSessionBeforeNetworkRequest() throws Exception {
        login();
        var old = (ClearBarnClient.Login) session.getAttribute(SessionAccess.LOGIN);
        session.setAttribute(SessionAccess.LOGIN, new ClearBarnClient.Login(old.issuer(), old.subject(), old.organization(),
            old.token(), old.introspection(), Instant.EPOCH, old.csrf()));
        mvc.perform(get(JOURNALS).session(session)).andExpect(status().isUnauthorized());
        assertTrue(session.isInvalid());
        assertEquals(1, checks);
    }

    @Test
    void ownerIsStillRestrictedToAllowedBranchesAndCanLogOutLocally() throws Exception {
        context = context.replace("manager", "owner").replace("assigned_locations", "organization").replace("[101]", "[]");
        login();
        var result = mvc.perform(get(SESSION).session(session)).andExpect(jsonPath("$.role").value("owner"))
            .andExpect(jsonPath("$.allowedLocationIds").isEmpty()).andReturn();
        var csrf = mapper.readTree(result.getResponse().getContentAsString()).get("csrfToken").asString();
        mvc.perform(get(JOURNALS).session(session)).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(post(JOURNALS).session(session).header(CSRF, csrf).contentType("application/json")
                .content("""
                    {"name":"Example","templateId":"00000000-0000-4000-8000-000000000007","templateVersion":0,"locationId":101}
                    """))
            .andExpect(status().isForbidden());
        mvc.perform(post("/auth/logout").session(session).header(CSRF, csrf))
            .andExpect(status().isNoContent()).andExpect(header().string("Set-Cookie",
                org.hamcrest.Matchers.containsString("__Host-LogBuilder=;")));
        assertTrue(session.isInvalid());
    }

    @Test
    void cannotLogInWithMismatchedIdentityOrUnboundOrganization() throws Exception {
        String valid = context;
        for (String invalid : List.of(
                valid.replace(CLIENT, USER), valid.replace(USER, CLIENT), valid.replace("openid", "directory:read"),
                valid.replace("\"active\":true", "\"active\":false"))) {
            context = invalid;
            String state = sign(begin("/"), CLIENT, null, 300);
            mvc.perform(get(CALLBACK).session(session).param("state", state).param("code", "abc+123"))
                .andExpect(status().isUnauthorized());
            assertNull(session.getAttribute(SessionAccess.LOGIN));
        }
        sql.update("insert into organization(id,issuer) values(91,'https://another.test')");
        context = valid.replace("\"organization_id\":42", "\"organization_id\":91");
        String state = sign(begin("/"), CLIENT, null, 300);
        mvc.perform(get(CALLBACK).session(session).param("state", state).param("code", "abc+123"))
            .andExpect(status().isForbidden());
        assertNull(session.getAttribute(SessionAccess.LOGIN));
    }

    @Test
    void validatesConfigurationBeforeAnyExchange() {
        var settings = new OidcSettings();
        settings.setIssuer("https://id.test");
        settings.setClientId(CLIENT);
        settings.setClientSecret("test-only");
        for (String address : List.of("http://logs.test" + CALLBACK, "https://logs.test" + CALLBACK + "?%73tate=x",
                "https://logs.test" + CALLBACK + "#fragment", "https://logs.test/other")) {
            settings.setRedirectUri(address);
            assertThrows(IllegalArgumentException.class, settings::validate);
        }
        settings.setRedirectUri("https://logs.test" + CALLBACK);
        settings.validate();
        settings.setIssuer("https://id.test/");
        assertThrows(IllegalArgumentException.class, settings::validate);
    }

    @Test
    void logoutRequiresCsrfAndWorksDuringProviderOutage() throws Exception {
        login();
        String csrf = csrf();
        mvc.perform(post("/auth/logout").session(session)).andExpect(status().isForbidden());
        providerStatus = HttpStatus.SERVICE_UNAVAILABLE;
        mvc.perform(post("/auth/logout").session(session).header(CSRF, csrf).param("global", "true"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.logoutUrl").value("https://id.test/oidc/logout"));
        assertTrue(session.isInvalid());
        assertEquals(2, checks);
    }
}
