package ru.clearbarn.logbuilder.directory;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public class DirectoryClient {
    record Snapshot(List<JsonNode> rows, String cursor) { }
    record Changes(List<JsonNode> events, String cursor, boolean hasMore) { }

    private final DirectoryProperties properties;
    private final RestClient http;
    private final JsonMapper json;
    private String accessToken;
    private Instant expiresAt = Instant.MIN;

    DirectoryClient(DirectoryProperties properties, JsonMapper json) {
        this(properties, json, builder(properties).build());
    }

    DirectoryClient(DirectoryProperties properties, JsonMapper json, RestClient http) {
        properties.validate();
        this.properties = properties;
        this.json = json;
        this.http = http;
    }

    private static RestClient.Builder builder(DirectoryProperties properties) {
        properties.validate();
        var transport = HttpClient.newBuilder().connectTimeout(properties.getConnectTimeout())
            .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(transport);
        factory.setReadTimeout(properties.getReadTimeout());
        return RestClient.builder().baseUrl(properties.getBaseUrl().toString()).requestFactory(factory);
    }

    Snapshot snapshot(String resource) {
        return snapshot(resource, true);
    }

    synchronized Snapshot snapshot(String resource, boolean includeInactive) {
        var rows = new ArrayList<JsonNode>();
        var seen = new java.util.HashSet<String>();
        String pageCursor = null;
        String deltaCursor = null;
        for (int page = 0; page < properties.getMaxPages(); page++) {
            Map<String, String> query = pageCursor == null
                ? Map.of("include_inactive", Boolean.toString(includeInactive), "limit", Integer.toString(properties.getPageSize()))
                : Map.of("page_cursor", pageCursor);
            var body = get("/api/v1/external/directory/" + resource, query);
            String currentDelta = cursor(body, "delta_cursor");
            if (deltaCursor != null && !deltaCursor.equals(currentDelta)) throw malformed();
            deltaCursor = currentDelta;
            rows.addAll(array(body, "data"));
            var paging = body.path("page");
            boolean hasMore = bool(paging, "has_more");
            if (!hasMore) return new Snapshot(List.copyOf(rows), deltaCursor);
            pageCursor = cursor(paging, "next_cursor");
            if (!seen.add(pageCursor)) throw malformed();
        }
        throw new DirectoryException("Directory snapshot exceeded max-pages");
    }

    synchronized Changes changes(String cursor) {
        var body = get("/api/v1/external/directory/changes", Map.of("cursor", cursor));
        return new Changes(array(body, "data"), cursor(body, "next_cursor"), bool(body, "has_more"));
    }

    synchronized JsonNode location(long id) {
        var data = get("/api/v1/external/directory/locations/" + id,
            Map.of("include_inactive", "true")).path("data");
        if (!data.isObject()) throw malformed();
        return data;
    }

    private JsonNode get(String path, Map<String, String> query) {
        for (int attempt = 0; attempt < 2; attempt++) {
            ensureToken();
            try {
                return exchange(http.get().uri(builder -> {
                    builder.path(path);
                    query.forEach((key, value) -> builder.queryParam(key, "{q_" + key + "}"));
                    var variables = new java.util.HashMap<String, String>();
                    query.forEach((key, value) -> variables.put("q_" + key, value));
                    return builder.build(variables);
                }).headers(headers -> headers.setBearerAuth(accessToken)));
            } catch (DirectoryException error) {
                if (error.status() != 401 || attempt == 1) throw error;
                accessToken = null;
            }
        }
        throw new IllegalStateException("Unreachable directory retry");
    }

    private void ensureToken() {
        if (accessToken != null && Instant.now().isBefore(expiresAt)) return;
        Instant requestedAt = Instant.now();
        var data = exchange(http.post().uri("/api/v1/external/auth/token")
            .contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("client_id", properties.getClientId(), "client_secret", properties.getClientSecret())))
            .path("data");
        String token = text(data, "access_token");
        if (!"bearer".equalsIgnoreCase(text(data, "token_type"))
                || !List.of(text(data, "scope").split(" ")).contains("directory:read")
                || !data.path("expires_in").canConvertToLong() || data.path("expires_in").asLong() < 1
                || data.path("expires_in").asLong() > 86400 || token.chars().anyMatch(Character::isWhitespace)) {
            throw malformed();
        }
        expiresAt = requestedAt.plusSeconds(Math.max(0, data.path("expires_in").asLong() - 30));
        accessToken = token;
    }

    private JsonNode exchange(RestClient.RequestHeadersSpec<?> request) {
        try {
            return request.accept(MediaType.APPLICATION_JSON).exchange((sent, response) -> {
                int status = response.getStatusCode().value();
                if (status != 200) {
                    throw new DirectoryException(status, retryAfter(response.getHeaders().getFirst("Retry-After")));
                }
                var body = json.readTree(response.getBody());
                if (body == null || !body.isObject()) throw malformed();
                return body;
            });
        } catch (DirectoryException error) {
            throw error;
        } catch (RuntimeException error) {
            // Transport and decoder exceptions can contain URLs or response bodies.
            throw new DirectoryException("Directory transport or JSON decoding failed");
        }
    }

    private static Duration retryAfter(String value) {
        if (value == null) return Duration.ZERO;
        try {
            return Duration.ofSeconds(Math.max(0, Long.parseLong(value)));
        } catch (RuntimeException ignored) {
            try {
                var duration = Duration.between(Instant.now(),
                    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                return duration.isNegative() ? Duration.ZERO : duration;
            } catch (RuntimeException invalid) {
                return Duration.ZERO;
            }
        }
    }

    static String text(JsonNode node, String field) {
        var value = node.path(field);
        if (!value.isString() || value.asString().isBlank()) throw malformed();
        return value.asString();
    }

    private static String cursor(JsonNode node, String field) {
        String value = text(node, field);
        if (value.length() > 4096) throw malformed();
        return value;
    }

    static List<JsonNode> array(JsonNode node, String field) {
        var value = node.path(field);
        if (!value.isArray()) throw malformed();
        var result = new ArrayList<JsonNode>();
        value.forEach(result::add);
        return List.copyOf(result);
    }

    private static boolean bool(JsonNode node, String field) {
        var value = node.path(field);
        if (!value.isBoolean()) throw malformed();
        return value.asBoolean();
    }

    static DirectoryException malformed() {
        return new DirectoryException("Directory API returned an invalid response");
    }
}
