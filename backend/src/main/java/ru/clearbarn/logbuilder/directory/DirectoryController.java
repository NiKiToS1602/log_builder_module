package ru.clearbarn.logbuilder.directory;

import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.access.JournalAccess;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static ru.clearbarn.logbuilder.access.JournalAccess.REQUEST_ATTRIBUTE;

@RestController
class DirectoryController {
    record DirectoryView(List<JsonNode> employees, List<JsonNode> locations, Instant syncedAt) { }

    private final JdbcTemplate sql;
    private final JsonMapper json;
    private final ObjectProvider<LocalDirectoryPreview> preview;
    private final JournalDirectory directory;
    private final BranchTimeZones zones;

    DirectoryController(JdbcTemplate sql, JsonMapper json, ObjectProvider<LocalDirectoryPreview> preview,
            JournalDirectory directory, BranchTimeZones zones) {
        this.zones = zones;
        this.sql = sql;
        this.json = json;
        this.preview = preview;
        this.directory = directory;
    }

    private static final String ZONE = "/api/v1/directory/locations/{locationId}/time-zone";

    @GetMapping(ZONE)
    BranchTimeZones.Setting zone(
            @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
            @PathVariable long locationId) {
        return zones.get(access, locationId);
    }

    @PutMapping(ZONE)
    BranchTimeZones.Setting updateZone(
            @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
            @PathVariable long locationId, @RequestBody BranchTimeZones.Update request) {
        if (request.timeZone() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Укажите timeZone.");
        return zones.set(access, locationId, request.timeZone());
    }

    @DeleteMapping(ZONE)
    BranchTimeZones.Setting resetZone(
            @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
            @PathVariable long locationId) {
        return zones.set(access, locationId, null);
    }

    @GetMapping("/api/v1/directory/options")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    ResponseEntity<JournalDirectory.Options> options(
            @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
            @RequestParam(required = false) Long locationId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(directory.options(access, locationId));
    }

    @GetMapping("/api/v1/directory")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    ResponseEntity<DirectoryView> directory(
            @Parameter(hidden = true) @RequestAttribute(name = REQUEST_ATTRIBUTE, required = false) JournalAccess access,
            HttpServletRequest request) {
        if (access == null) {
            var local = preview.getIfAvailable();
            access = local == null ? null : local.authenticate(request.getHeader("Authorization"));
        }
        if (access == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Требуется вход.");
        if (access.role() != JournalAccess.Role.OWNER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Полный справочник доступен владельцу организации.");
        }
        long organization = access.organizationId();
        var checkpoints = sql.query("""
            select updated_at from directory_sync_checkpoint where organization_id=? and resource in ('members','locations')
            """, (row, index) -> row.getTimestamp(1).toInstant(), organization);
        if (checkpoints.size() != 2) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Справочник ещё загружается.");
        }
        var locations = sql.query("""
            select (case when zone_override is null then source_payload
                         else source_payload || jsonb_build_object('time_zone', zone_override) end)::text
            from directory_location
            where organization_id=? and is_removed=false and source_payload is not null
            order by lower(name), location_id
            """, (row, index) -> json.readTree(row.getString(1)), organization);
        var employees = sql.query("""
            select source_payload::text from directory_member
            where organization_id=? and is_removed=false and source_payload is not null
            order by lower(full_name), member_uid
            """, (row, index) -> json.readTree(row.getString(1)), organization);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Pragma", "no-cache")
            .body(new DirectoryView(employees, locations, checkpoints.stream().min(Instant::compareTo).orElseThrow()));
    }
}
