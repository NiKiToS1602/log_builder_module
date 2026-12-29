package ru.clearbarn.logbuilder.journal;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Encoding;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import java.net.URI;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import ru.clearbarn.logbuilder.access.JournalAccess;

import static ru.clearbarn.logbuilder.access.JournalAccess.REQUEST_ATTRIBUTE;

@RestController
@RequestMapping("/api/v1/journals/{journalId}/entries")
class EntryController {
    private final EntryService entries;

    private final EntryCorrections corrections;

    EntryController(EntryService entries, EntryCorrections corrections) {
        this.corrections = corrections;
        this.entries = entries;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ResponseEntity<EntryApi.Detail> create(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID journalId, @RequestHeader("Idempotency-Key") String key,
        @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            description = "JSON или часть entry и изображения с именами по UUID столбцов",
            content = {
                @Content(mediaType = "application/json", schema = @Schema(implementation = EntryApi.Create.class)),
                @Content(mediaType = "multipart/form-data", schema = @Schema(implementation = EntryApi.CreateForm.class),
                    encoding = @Encoding(name = "entry", contentType = "application/json"))
            })
        @RequestBody byte[] body
    ) {
        return created(journalId, entries.create(access, journalId, key, EntryRequest.parse(body), Map.of()));
    }

    @Hidden
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ResponseEntity<EntryApi.Detail> createWithImages(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID journalId, @RequestHeader("Idempotency-Key") String key,
        @RequestPart("entry") byte[] body, MultipartHttpServletRequest request
    ) {
        return created(journalId, entries.create(access, journalId, key, EntryRequest.parse(body),
            entries.readImages(access, journalId, request.getMultiFileMap())));
    }

    private ResponseEntity<EntryApi.Detail> created(UUID journalId, EntryApi.Detail result) {
        return ResponseEntity.created(URI.create("/api/v1/journals/" + journalId + "/entries/" + result.id()))
            .body(result);
    }

    @PatchMapping(value = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    EntryApi.Detail correct(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID journalId, @PathVariable UUID id,
        @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            description = "JSON или часть entry и изображения с именами по UUID столбцов",
            content = {
                @Content(mediaType = "application/json", schema = @Schema(implementation = EntryApi.Correction.class)),
                @Content(mediaType = "multipart/form-data", schema = @Schema(implementation = EntryApi.CorrectionForm.class),
                    encoding = @Encoding(name = "entry", contentType = "application/json"))
            })
        @RequestBody byte[] body
    ) {
        return corrections.correct(access, journalId, id, EntryRequest.correction(body), Map.of());
    }

    @Hidden
    @PatchMapping(value = "/{id}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    EntryApi.Detail correctWithImages(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID journalId, @PathVariable UUID id, @RequestPart("entry") byte[] body,
        MultipartHttpServletRequest request
    ) {
        return corrections.correct(access, journalId, id, EntryRequest.correction(body),
            entries.readImages(access, journalId, request.getMultiFileMap()));
    }

    @PostMapping("/{id}/cells/{columnId}/confirm")
    EntryApi.Detail confirm(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID journalId, @PathVariable UUID id, @PathVariable UUID columnId,
        @RequestHeader(name = "Idempotency-Key", required = false) String key,
        @RequestBody(required = false) byte[] body
    ) {
        if (body != null && body.length > 0) throw EntryRequest.invalid("Подтверждение не принимает данные клиента.");
        return entries.confirm(access, journalId, id, columnId, key);
    }

    @GetMapping("/{id}/cells/{columnId}/image")
    ResponseEntity<byte[]> image(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID journalId, @PathVariable UUID id, @PathVariable UUID columnId
    ) {
        var image = entries.image(access, journalId, id, columnId);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(image.getMediaType()))
            .cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff")
            .body(image.getContent());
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
