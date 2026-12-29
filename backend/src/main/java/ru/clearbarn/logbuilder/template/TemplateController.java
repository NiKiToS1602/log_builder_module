package ru.clearbarn.logbuilder.template;

import io.swagger.v3.oas.annotations.Parameter;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import ru.clearbarn.logbuilder.access.JournalAccess;
import static ru.clearbarn.logbuilder.access.JournalAccess.REQUEST_ATTRIBUTE;
import static ru.clearbarn.logbuilder.template.TemplateApi.*;

@RestController
@RequestMapping("/api/v1/templates")
class TemplateController {
    private final TemplateService templates;

    private final SystemTemplates library;

    TemplateController(TemplateService templates, SystemTemplates library) {
        this.library = library;
        this.templates = templates;
    }

    @GetMapping
    TemplatePage list(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @RequestParam(defaultValue = "0") int page,
        @RequestParam(defaultValue = "50") int size,
        @RequestParam(defaultValue = "false") boolean includeArchived
    ) {
        return templates.list(access, page, size, includeArchived);
    }

    @GetMapping("/system")
    List<SystemTemplates.Edition> system(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access
    ) {
        return library.list(access);
    }

    @GetMapping("/{id}")
    TemplateDetail get(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID id
    ) {
        return templates.get(access, id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ResponseEntity<TemplateDetail> create(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @RequestBody CreateTemplate request
    ) {
        var result = templates.create(access, request);
        return ResponseEntity.created(URI.create("/api/v1/templates/" + result.template().id())).body(result);
    }

    @PutMapping("/{id}")
    TemplateDetail update(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID id,
        @RequestBody UpdateTemplate request
    ) {
        return templates.update(access, id, request);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void archive(
        @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
        @PathVariable UUID id,
        @RequestParam long version
    ) {
        templates.archive(access, id, version);
    }
}
