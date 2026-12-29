package ru.clearbarn.logbuilder.journal;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.io.IOException;
import java.util.UUID;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import ru.clearbarn.logbuilder.access.JournalAccess;

import static ru.clearbarn.logbuilder.access.JournalAccess.REQUEST_ATTRIBUTE;

@RestController
@RequestMapping("/api/v1/journals/{journalId}/history")
class HistoryController {
    private final HistoryService history;

    HistoryController(HistoryService history) {
        this.history = history;
    }

    @GetMapping
    HistoryApi.Page list(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID journalId, @ParameterObject HistoryApi.Filter filter,
        @RequestParam(defaultValue = "50") int limit, @RequestParam(required = false) String cursor
    ) {
        return history.list(access, journalId, filter, limit, cursor);
    }

    @ApiResponse(responseCode = "200", description = "По одной строке на событие выбранного периода", content = {
        @Content(mediaType = "application/pdf", schema = @Schema(type = "string", format = "binary")),
        @Content(mediaType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            schema = @Schema(type = "string", format = "binary"))
    })
    @GetMapping("/export.{format:xlsx|pdf}")
    ResponseEntity<byte[]> export(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID journalId, @ParameterObject HistoryApi.Filter filter,
        @Parameter(schema = @Schema(allowableValues = {"xlsx", "pdf"})) @PathVariable String format
    ) throws IOException {
        var type = "pdf".equals(format) ? MediaType.APPLICATION_PDF :
            MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        var attachment = ContentDisposition.attachment().filename("history-" + journalId + "." + format).build();
        return ResponseEntity.ok().contentType(type).cacheControl(CacheControl.noStore())
            .header(HttpHeaders.CONTENT_DISPOSITION, attachment.toString())
            .header("X-Content-Type-Options", "nosniff")
            .body(history.export(access, journalId, filter, format));
    }
}
