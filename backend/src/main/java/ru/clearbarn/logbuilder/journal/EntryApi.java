package ru.clearbarn.logbuilder.journal;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public final class EntryApi {
    private EntryApi() {}

    @io.swagger.v3.oas.annotations.media.Schema(name = "EntryCreate")
    public record Create(Long schemaVersion, Map<String, JsonNode> values, List<String> skippedColumns,
                         String clientDate) {}

    @io.swagger.v3.oas.annotations.media.Schema(name = "EntryCorrection")
    public record Correction(Long version, String reason, Map<String, JsonNode> values,
                             List<String> skippedColumns) {}

    @io.swagger.v3.oas.annotations.media.Schema(requiredProperties = "entry", additionalPropertiesSchema = BinaryImage.class)
    public record CreateForm(Create entry) {}

    @io.swagger.v3.oas.annotations.media.Schema(requiredProperties = "entry", additionalPropertiesSchema = BinaryImage.class)
    public record CorrectionForm(Correction entry) {}

    @io.swagger.v3.oas.annotations.media.Schema(type = "string", format = "binary")
    public static final class BinaryImage {}

    public record Warning(UUID columnId, String code) {}

    public record Confirmation(UUID confirmerUid, String fullName, String role, Instant confirmedAt) {}

    public record Attachment(String originalName, String mediaType, long sizeBytes) {}

    @io.swagger.v3.oas.annotations.media.Schema(name = "EntryDetail")
    public record Detail(UUID id, long number, long schemaVersion, long version, UUID authorUid, Instant createdAt,
                         Map<UUID, Object> values, List<UUID> skippedColumns, Map<UUID, String> states,
                         List<Warning> warnings) {}

    @io.swagger.v3.oas.annotations.media.Schema(name = "EntryPage")
    public record Page(List<Detail> items, String nextCursor) {}
}
