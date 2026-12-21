package ru.clearbarn.logbuilder.access;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.oauth2.sdk.ResponseType;
import com.nimbusds.oauth2.sdk.Scope;
import com.nimbusds.oauth2.sdk.auth.ClientSecretBasic;
import com.nimbusds.oauth2.sdk.auth.Secret;
import com.nimbusds.oauth2.sdk.id.ClientID;
import com.nimbusds.oauth2.sdk.id.Issuer;
import com.nimbusds.oauth2.sdk.id.State;
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod;
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier;
import com.nimbusds.oauth2.sdk.util.URLUtils;
import com.nimbusds.openid.connect.sdk.AuthenticationRequest;
import com.nimbusds.openid.connect.sdk.Nonce;
import com.nimbusds.openid.connect.sdk.validators.IDTokenValidator;
import java.net.URI;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static ru.clearbarn.logbuilder.access.SignInFailure.*;

final class ClearBarnClient {
    record Endpoints(URI authorize, URI token, URI jwks, URI introspection) { }
    record Attempt(State state, Nonce nonce, CodeVerifier verifier, Endpoints endpoints,
                   String returnTo, Instant deadline) {
        @Override public String toString() { return "OIDC attempt"; }
    }
    record Login(String issuer, UUID subject, long organization, String token, URI introspection,
                 Instant expiresAt, String csrf) {
        @Override public String toString() { return "ClearBarn session"; }
    }
    record Verified(JournalAccess access, Instant expiresAt) { }

    private final OidcSettings settings;
    private final RestClient http;
    private final JsonMapper json;
    private final ClientID clientId;
    private final ClientSecretBasic basic;

    ClearBarnClient(OidcSettings settings, RestClient http, JsonMapper json) {
        settings.validate();
        this.settings = settings;
        this.http = http;
        this.json = json;
        clientId = new ClientID(settings.getClientId());
        basic = new ClientSecretBasic(clientId, new Secret(settings.getClientSecret()));
    }

    Attempt begin(String returnTo) {
        var metadata = get(URI.create(settings.getIssuer() + "/.well-known/openid-configuration"));
        if (!settings.getIssuer().equals(text(metadata, "issuer"))) throw unavailable();
        var endpoints = new Endpoints(endpoint(metadata, "authorization_endpoint"), endpoint(metadata, "token_endpoint"),
            endpoint(metadata, "jwks_uri"), endpoint(metadata, "introspection_endpoint"));
        return new Attempt(new State(32), new Nonce(32), new CodeVerifier(), endpoints, returnTo,
            Instant.now().plusSeconds(300));
    }

    URI authorization(Attempt attempt) {
        return new AuthenticationRequest.Builder(new ResponseType("code"), new Scope("openid"),
            clientId, URI.create(settings.getRedirectUri()))
            .endpointURI(attempt.endpoints().authorize()).state(attempt.state()).nonce(attempt.nonce())
            .codeChallenge(attempt.verifier(), CodeChallengeMethod.S256).build().toURI();
    }

    Login exchange(Attempt attempt, String code) {
        var endpoints = attempt.endpoints();
        Instant started = Instant.now();
        var response = post(endpoints.token(), Map.of(
            "grant_type", List.of("authorization_code"), "code", List.of(code),
            "redirect_uri", List.of(settings.getRedirectUri()), "code_verifier", List.of(attempt.verifier().getValue())));
        if (!"Bearer".equalsIgnoreCase(text(response, "token_type")) || !"openid".equals(text(response, "scope"))) {
            throw unavailable();
        }
        long lifetime = number(response.get("expires_in"));
        if (lifetime > 3600) throw unavailable();
        String token = text(response, "access_token");
        UUID subject = verifyIdToken(text(response, "id_token"), attempt, get(endpoints.jwks()));
        Verified verified = inspect(endpoints.introspection(), token, subject, null);
        return new Login(settings.getIssuer(), subject, verified.access().organizationId(), token,
            endpoints.introspection(), earlier(started.plusSeconds(lifetime), verified.expiresAt()),
            new State(32).getValue());
    }

    private UUID verifyIdToken(String value, Attempt attempt, JsonNode keys) {
        JWKSet jwks;
        try {
            jwks = JWKSet.parse(json.writeValueAsString(keys));
        } catch (Exception invalidKeys) {
            throw unavailable();
        }
        try {
            var signed = SignedJWT.parse(value);
            if (!JWSAlgorithm.RS256.equals(signed.getHeader().getAlgorithm())
                    || signed.getHeader().getKeyID() == null || signed.getHeader().getKeyID().isBlank()) {
                throw unauthorized();
            }
            var validator = new IDTokenValidator(new Issuer(settings.getIssuer()), clientId, JWSAlgorithm.RS256, jwks);
            validator.setMaxClockSkew(0);
            var claims = validator.validate(signed, attempt.nonce());
            return uuid(claims.getSubject().getValue());
        } catch (Exception invalidToken) {
            throw unauthorized();
        }
    }

    Verified verify(Login login) {
        if (!settings.getIssuer().equals(login.issuer()) || !login.expiresAt().isAfter(Instant.now())) {
            throw unauthorized();
        }
        var result = inspect(login.introspection(), login.token(), login.subject(), login.organization());
        return new Verified(result.access(), earlier(login.expiresAt(), result.expiresAt()));
    }

    private Verified inspect(URI endpoint, String token, UUID subject, Long organization) {
        var data = post(endpoint, Map.of("token", List.of(token)));
        if (!data.path("active").isBoolean()) throw unavailable();
        if (!data.path("active").asBoolean()) throw unauthorized();
        long exp = number(data.get("exp"));
        if (exp > Instant.MAX.getEpochSecond()) throw unavailable();
        if (exp <= Instant.now().getEpochSecond()) throw unauthorized();
        long tenant = number(data.get("organization_id"));
        if (!settings.getClientId().equals(text(data, "client_id")) || !"openid".equals(text(data, "scope"))
                || !subject.equals(uuid(text(data, "sub"))) || organization != null && organization != tenant) {
            throw unauthorized();
        }
        var role = switch (text(data, "role")) {
            case "owner" -> JournalAccess.Role.OWNER;
            case "manager" -> JournalAccess.Role.MANAGER;
            case "employee" -> JournalAccess.Role.EMPLOYEE;
            default -> throw unavailable();
        };
        String scope = role == JournalAccess.Role.OWNER ? "organization" : "assigned_locations";
        if (!scope.equals(text(data, "location_scope")) || !data.path("allowed_location_ids").isArray()) {
            throw unavailable();
        }
        var allowed = new HashSet<Long>();
        for (var id : data.get("allowed_location_ids")) allowed.add(number(id));
        return new Verified(new JournalAccess(tenant, subject, role, allowed), Instant.ofEpochSecond(exp));
    }

    private URI endpoint(JsonNode metadata, String name) {
        try {
            URI endpoint = OidcSettings.https(text(metadata, name));
            if (!endpoint.getRawAuthority().equals(URI.create(settings.getIssuer()).getRawAuthority())) {
                throw unavailable();
            }
            return endpoint;
        } catch (IllegalArgumentException invalid) {
            throw unavailable();
        }
    }

    private JsonNode get(URI uri) {
        return request(http.get().uri(uri), false);
    }

    private JsonNode post(URI uri, Map<String, List<String>> params) {
        return request(http.post().uri(uri).header("Authorization", basic.toHTTPAuthorizationHeader())
            .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(URLUtils.serializeParameters(params)),
            params.containsKey("code"));
    }

    private JsonNode request(RestClient.RequestHeadersSpec<?> request, boolean exchangingCode) {
        try {
            return request.accept(MediaType.APPLICATION_JSON).exchange((sent, response) -> {
                int status = response.getStatusCode().value();
                if (status == 401) {
                    LoggerFactory.getLogger(ClearBarnClient.class).error("ClearBarn rejected OIDC client authentication");
                }
                if (exchangingCode && status == 400) throw unauthorized();
                if (status != 200) throw unavailable();
                var body = json.readTree(response.getBody());
                if (body == null || !body.isObject()) throw unavailable();
                return body;
            });
        } catch (SignInFailure error) {
            throw error;
        } catch (RuntimeException transportOrJsonError) {
            // Never propagate token responses, callback data or client authentication headers.
            throw unavailable();
        }
    }

    private static long number(JsonNode value) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 1) {
            throw unavailable();
        }
        return value.asLong();
    }

    private static String text(JsonNode node, String key) {
        var field = node.path(key);
        if (!field.isString() || field.asString().isBlank()) throw unavailable();
        return field.asString();
    }

    private static UUID uuid(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) return id;
        } catch (IllegalArgumentException ignored) { }
        throw unavailable();
    }

    private static Instant earlier(Instant a, Instant b) {
        Instant end = a.isBefore(b) ? a : b;
        if (!end.isAfter(Instant.now())) throw unauthorized();
        return end;
    }
}
