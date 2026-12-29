package ru.clearbarn.logbuilder.acceptance;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.oauth2.sdk.pkce.CodeChallenge;
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod;
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier;
import com.nimbusds.oauth2.sdk.util.URLUtils;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.SSLContext;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Local ClearBarn stand-in. Only the identity selection step is performed by the test. */
final class TestIdentityProvider implements AutoCloseable {
    static final String CLIENT = UUID.randomUUID().toString();
    static final String SECRET = "acceptance-only";
    static final String CALLBACK = "/auth/clearbarn/callback";

    record User(long organization, UUID uid, String role, String name) {}
    private record Grant(User user, String nonce, String challenge, String redirect) {}

    private final Map<String, Grant> grants = new ConcurrentHashMap<>();
    private final Map<String, User> tokens = new ConcurrentHashMap<>();
    private final JsonMapper json = new JsonMapper();
    private final RSAKey key;
    private final HttpsServer server;
    final String issuer;

    TestIdentityProvider(SSLContext tls) throws Exception {
        key = new RSAKeyGenerator(2048).keyID("acceptance").generate();
        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "https://127.0.0.1:" + server.getAddress().getPort();
        server.setHttpsConfigurator(new HttpsConfigurator(tls));
        server.createContext("/.well-known/openid-configuration", exchange -> respond(exchange, Map.of(
            "issuer", issuer, "authorization_endpoint", issuer + "/authorize", "token_endpoint", issuer + "/token",
            "jwks_uri", issuer + "/keys", "introspection_endpoint", issuer + "/check")));
        server.createContext("/keys", exchange -> respond(exchange, new JWKSet(key.toPublicJWK()).toJSONObject()));
        server.createContext("/token", this::token);
        server.createContext("/check", this::introspect);
        server.start();
    }

    URI authorize(URI location, URI app, User user) {
        assertEquals(issuer + "/authorize", location.resolve("/authorize").toString());
        assertEquals("/authorize", location.getPath());
        var params = URLUtils.parseParameters(location.getRawQuery());
        assertEquals(List.of(CLIENT), params.get("client_id"));
        assertEquals(List.of("S256"), params.get("code_challenge_method"));
        String redirect = app.resolve(CALLBACK).toString();
        assertEquals(List.of(redirect), params.get("redirect_uri"));
        var code = UUID.randomUUID().toString();
        grants.put(code, new Grant(user, params.get("nonce").getFirst(), params.get("code_challenge").getFirst(), redirect));
        return URI.create(redirect + "?code=" + code + "&state=" + params.get("state").getFirst());
    }

    private void token(HttpExchange exchange) throws IOException {
        var form = form(exchange);
        var grant = grants.remove(form.get("code").getFirst());
        var challenge = CodeChallenge.compute(CodeChallengeMethod.S256, new CodeVerifier(form.get("code_verifier").getFirst()));
        if (grant == null || !grant.challenge().equals(challenge.getValue())
                || !form.get("redirect_uri").equals(List.of(grant.redirect()))) {
            exchange.sendResponseHeaders(400, -1);
            exchange.close();
            return;
        }
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
            new JWTClaimsSet.Builder().issuer(issuer).subject(grant.user().uid().toString()).audience(CLIENT)
                .issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(600)))
                .claim("nonce", grant.nonce()).build());
        try {
            jwt.sign(new RSASSASigner(key));
        } catch (com.nimbusds.jose.JOSEException error) {
            throw new IOException(error);
        }
        var token = UUID.randomUUID().toString();
        tokens.put(token, grant.user());
        respond(exchange, Map.of("token_type", "Bearer", "scope", "openid", "access_token", token,
            "expires_in", 600, "id_token", jwt.serialize()));
    }

    private void introspect(HttpExchange exchange) throws IOException {
        var user = tokens.get(form(exchange).get("token").getFirst());
        if (user == null) {
            respond(exchange, Map.of("active", false));
            return;
        }
        respond(exchange, Map.of("active", true, "client_id", CLIENT, "sub", user.uid(), "scope", "openid",
            "exp", Instant.now().plusSeconds(600).getEpochSecond(), "organization_id", user.organization(),
            "role", user.role(), "location_scope", user.role().equals("owner") ? "organization" : "assigned_locations", "allowed_location_ids", List.of(101)));
    }

    private Map<String, List<String>> form(HttpExchange exchange) throws IOException {
        var basic = Base64.getEncoder().encodeToString((CLIENT + ":" + SECRET).getBytes(StandardCharsets.UTF_8));
        if (!("Basic " + basic).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
            throw new IOException("Unexpected OIDC client");
        }
        return URLUtils.parseParameters(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private void respond(HttpExchange exchange, Object body) throws IOException {
        try (exchange) {
            byte[] data = json.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
        }
    }

    @Override public void close() {
        server.stop(0);
    }
}
