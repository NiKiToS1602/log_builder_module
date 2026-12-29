package ru.clearbarn.logbuilder.journal;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

final class EntryRequest {
    // Preserve decimal input and reject duplicate column IDs before binding the dynamic map.
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
            DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .build();

    private EntryRequest() {}

    static EntryApi.Create parse(byte[] body) {
        try {
            var request = JSON.readValue(body, EntryApi.Create.class);
            if (request == null || request.schemaVersion() == null || request.schemaVersion() < 0
                    || request.values() == null) {
                throw invalid("Передайте schemaVersion и объект values.");
            }
            return request;
        } catch (JacksonException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Некорректный JSON записи.");
        }
    }

    static EntryApi.Correction correction(byte[] body) {
        try {
            var change = JSON.readValue(body, EntryApi.Correction.class);
            if (change == null || change.version() == null || change.version() < 0 || change.values() == null
                    || change.reason() == null || change.reason().isBlank() || change.reason().indexOf(0) >= 0) {
                throw invalid("Передайте версию записи, причину исправления и объект values.");
            }
            return change;
        } catch (JacksonException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Некорректный JSON исправления.");
        }
    }

    static String hash(EntryApi.Create request, Map<String, EntryImage> images) {
        // Keep hashes from JSON-only clients stable across upgrades.
        if (images.isEmpty()) return sha256(JSON.writeValueAsBytes(request));
        var files = new TreeMap<String, Object>();
        images.forEach((id, image) -> files.put(id, Map.of(
            "name", image.name(), "type", image.mediaType(), "sha256", image.sha256())));
        return sha256(JSON.writeValueAsBytes(Map.of("entry", request, "images", files)));
    }

    static String sha256(byte[] bytes) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, message);
    }
}
