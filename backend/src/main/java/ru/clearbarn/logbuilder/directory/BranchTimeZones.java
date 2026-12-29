package ru.clearbarn.logbuilder.directory;

import java.time.ZoneId;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.access.JournalAccess;

@Service
public class BranchTimeZones {
    private static final Set<String> ZONES = ZoneId.getAvailableZoneIds();
    private final JdbcTemplate sql;

    public record Setting(String timeZone, String source) {}
    @io.swagger.v3.oas.annotations.media.Schema(name = "ZoneUpdate")
    public record Update(String timeZone) {}

    BranchTimeZones(JdbcTemplate sql) {
        this.sql = sql;
    }

    static Setting resolve(String override, String directory) {
        if (override != null && ZONES.contains(override)) return new Setting(override, "owner");
        if (directory != null && ZONES.contains(directory)) return new Setting(directory, "directory");
        return new Setting("UTC", "default");
    }

    public ZoneId zone(JournalAccess access, Long locationId) {
        return locationId == null ? ZoneId.of("UTC") : ZoneId.of(get(access, locationId).timeZone());
    }

    public Setting get(JournalAccess access, long locationId) {
        requireAccess(access, locationId);
        return sql.query("""
            select zone_override, source_payload->>'time_zone' from directory_location
             where organization_id=? and location_id=?
            """, (rs, i) -> resolve(rs.getString(1), rs.getString(2)), access.organizationId(), locationId)
            .stream().findFirst().orElseThrow(BranchTimeZones::missing);
    }

    @Transactional
    public Setting set(JournalAccess access, long locationId, String zone) {
        requireAccess(access, locationId);
        if (access.role() != JournalAccess.Role.OWNER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Изменять часовой пояс может только владелец.");
        }
        if (zone != null && !ZONES.contains(zone)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Укажите часовой пояс IANA.");
        }
        if (sql.update("""
            update directory_location set zone_override=?
             where organization_id=? and location_id=? and not is_removed
            """, zone, access.organizationId(), locationId) != 1) throw missing();
        return get(access, locationId);
    }

    private static void requireAccess(JournalAccess access, long id) {
        if (access == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Требуется вход.");
        if (!access.allowedLocationIds().contains(id)) throw missing();
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Филиал недоступен.");
    }
}
