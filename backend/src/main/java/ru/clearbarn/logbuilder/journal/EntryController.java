package ru.clearbarn.logbuilder.journal;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import ru.clearbarn.logbuilder.access.JournalAccess;

import static ru.clearbarn.logbuilder.access.JournalAccess.REQUEST_ATTRIBUTE;

@RestController
@RequestMapping("/api/v1/journals/{journalId}/entries")
class EntryController {
    private final EntryService entries;

    EntryController(EntryService entries) {
        this.entries = entries;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ResponseEntity<EntryApi.Detail> create(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID journalId, @RequestHeader("Idempotency-Key") String key,
        @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = EntryApi.Create.class)))
        @RequestBody byte[] body
    ) {
        var result = entries.create(access, journalId, key, EntryRequest.parse(body));
        return ResponseEntity.created(URI.create("/api/v1/journals/" + journalId + "/entries/" + result.id()))
            .body(result);
    }

    @GetMapping
    EntryApi.Page list(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID journalId, @RequestParam(defaultValue = "50") int limit,
        @RequestParam(required = false) Long cursor
    ) {
        return entries.list(access, journalId, limit, cursor);
    }

    @GetMapping("/{id}")
    EntryApi.Detail get(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID journalId, @PathVariable UUID id
    ) {
        return entries.get(access, journalId, id);
    }
}
