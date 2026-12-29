package ru.clearbarn.logbuilder.directory;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.access.JournalAccess;

@Repository
public class JournalDirectory {
    public record Location(long id, String name, String legalEntityName, String timeZone) {}
    public record Employee(UUID memberUid, String fullName, String role) {}
    public record Options(List<Location> locations, List<Employee> employees) {}

    private static final String ELIGIBLE = """
        from directory_active_member_location a
        join directory_member m on m.organization_id=a.organization_id and m.member_uid=a.member_uid
        join directory_location l on l.organization_id=a.organization_id and l.location_id=a.location_id
        where a.organization_id=:org and a.location_id in (:locations)
          and not m.is_removed and m.status='active' and not l.is_removed and l.status='active'
        """;

    private final NamedParameterJdbcTemplate sql;

    public JournalDirectory(NamedParameterJdbcTemplate sql) {
        this.sql = sql;
    }

    Options options(JournalAccess access, Long locationId) {
        if (access == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Требуется вход.");
        var ids = scope(access, locationId);
        if (ids.isEmpty()) return new Options(List.of(), List.of());
        var params = Map.of("org", access.organizationId(), "locations", ids);
        var locations = sql.query("""
            select location_id, name, source_payload #>> '{legal_entity,name}' as legal_name,
                zone_override, source_payload ->> 'time_zone'
            from directory_location where organization_id=:org and location_id in (:locations)
              and status='active' and not is_removed
            order by lower(name), location_id
            """, params, (row, i) -> new Location(row.getLong(1), row.getString(2), row.getString(3),
                BranchTimeZones.resolve(row.getString(4), row.getString(5)).timeZone()));
        var employees = sql.query("select distinct m.member_uid, m.full_name, m.role " + ELIGIBLE
            + " order by m.full_name, m.member_uid", params,
            (row, i) -> new Employee(row.getObject(1, UUID.class), row.getString(2), row.getString(3)));
        return new Options(locations, employees);
    }

    public boolean eligible(JournalAccess access, Long locationId, UUID uid) {
        var ids = scope(access, locationId);
        return !ids.isEmpty() && Boolean.TRUE.equals(sql.queryForObject(
            "select exists(select 1 " + ELIGIBLE + " and m.member_uid=:uid)",
            Map.of("org", access.organizationId(), "locations", ids, "uid", uid), Boolean.class));
    }

    private static Set<Long> scope(JournalAccess access, Long locationId) {
        if (locationId == null) return access.allowedLocationIds();
        if (locationId <= 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Некорректный филиал.");
        if (!access.allowedLocationIds().contains(locationId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Филиал недоступен.");
        }
        return Set.of(locationId);
    }
}
