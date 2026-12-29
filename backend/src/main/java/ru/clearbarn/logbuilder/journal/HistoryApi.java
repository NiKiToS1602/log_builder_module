package ru.clearbarn.logbuilder.journal;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;

public final class HistoryApi {
    private HistoryApi() {}

    public record Filter(@DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                         @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                         Long locationId, UUID actorUid, UUID authorUid, UUID entryId, String eventType) {}

    public record Event(UUID id, Instant occurredAt, String eventType, UUID actorUid, String actorName,
                        String actorRole, UUID columnId, EntryApi.Detail entry,
                        Map<String, Object> before, Map<String, Object> after) {}

    @io.swagger.v3.oas.annotations.media.Schema(name = "HistoryPage")
    public record Page(List<Event> items, String nextCursor) {}
}
