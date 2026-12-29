package ru.clearbarn.logbuilder.journal;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public final class EntryApi {
    private EntryApi() {}

    public record Create(Long schemaVersion, Map<String, JsonNode> values, List<String> skippedColumns,
                         String clientDate) {}

    public record Correction(Long version, String reason, Map<String, JsonNode> values,
                             List<String> skippedColumns) {}

    public record Warning(UUID columnId, String code) {}

    public record Confirmation(UUID confirmerUid, String fullName, String role, Instant confirmedAt) {}

    public record Attachment(String originalName, String mediaType, long sizeBytes) {}

    public record Detail(UUID id, long number, long schemaVersion, long version, UUID authorUid, Instant createdAt,
                         Map<UUID, Object> values, List<UUID> skippedColumns, Map<UUID, String> states,
                         List<Warning> warnings) {}

    public record Page(List<Detail> items, String nextCursor) {}
}
