package ru.clearbarn.logbuilder.journal;

import io.swagger.v3.oas.annotations.Parameter;
import java.util.UUID;
import org.springdoc.core.annotations.ParameterObject;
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
}
