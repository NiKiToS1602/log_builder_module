package ru.clearbarn.logbuilder.directory;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static ru.clearbarn.logbuilder.directory.DirectoryClient.*;

class DirectoryStore {
    private final JdbcTemplate sql;
    private final JsonMapper json;
    private final DirectoryProperties properties;

    DirectoryStore(JdbcTemplate sql, JsonMapper json, DirectoryProperties properties) {
        this.sql = sql;
        this.json = json;
        this.properties = properties;
    }

    boolean lock() {
        // Transaction-scoped, shared across application instances. Hash collisions only serialize work.
        return Boolean.TRUE.equals(sql.queryForObject("select pg_try_advisory_xact_lock(?, ?)",
            Boolean.class, 0x43424c44, Long.hashCode(organization())));
    }

    void ensureOrganization() {
        sql.update("insert into organization(id, issuer) values (?, ?) on conflict do nothing",
            organization(), properties.getIssuer());
        String issuer = sql.queryForObject("select issuer from organization where id=?", String.class, organization());
        if (!properties.getIssuer().equals(issuer)) {
            throw new DirectoryException("Directory issuer does not match the existing organization");
        }
    }

    private String subscription(String resource) {
        return json.writeValueAsString(java.util.Map.of("include_inactive", !"active_members".equals(resource),
            "base_url", properties.getBaseUrl().toString(), "client_id", properties.getClientId()));
    }

    String checkpoint(String resource) {
        return sql.query("""
            select delta_cursor from directory_sync_checkpoint
            where organization_id=? and resource=? and subscription=?::jsonb
            """, (row, index) -> row.getString(1), organization(), resource, subscription(resource))
            .stream().findFirst().orElse(null);
    }

    void checkpoint(String resource, String cursor) {
        sql.update("""
            insert into directory_sync_checkpoint(organization_id, resource, subscription, delta_cursor)
            values (?, ?, ?::jsonb, ?)
            on conflict (organization_id, resource) do update
            set subscription=excluded.subscription, delta_cursor=excluded.delta_cursor, updated_at=now()
            """, organization(), resource, subscription(resource), cursor);
    }

    void beginSnapshot(String resource) {
        if ("active_members".equals(resource)) {
            sql.update("delete from directory_active_member_location where organization_id=?", organization());
        } else if ("members".equals(resource)) {
            sql.update("delete from directory_member_location where organization_id=?", organization());
            sql.update("""
                update directory_member set is_removed=true, primary_location_id=null, synced_at=now()
                where organization_id=?
                """, organization());
        } else {
            sql.update("update directory_location set is_removed=true, synced_at=now() where organization_id=?", organization());
        }
    }

    boolean hasLocation(long id) {
        return Boolean.TRUE.equals(sql.queryForObject("""
            select exists(select from directory_location where organization_id=? and location_id=?)
            """, Boolean.class, organization(), id));
    }

    void location(JsonNode row) {
        long id = positiveId(row, "id");
        String status = choice(row, "status", Set.of("active", "inactive", "archived"));
        sql.update("""
            insert into directory_location(organization_id, location_id, name, status, is_removed,
                external_updated_at, source_payload) values (?, ?, ?, ?, false, ?::timestamptz, ?::jsonb)
            on conflict (organization_id, location_id) do update set name=excluded.name, status=excluded.status,
                is_removed=false, external_updated_at=excluded.external_updated_at,
                source_payload=excluded.source_payload, synced_at=now()
            """, organization(), id, text(row, "name"), status, updatedAt(row), json.writeValueAsString(row));
    }

    void member(JsonNode row) {
        UUID uid = uuid(text(row, "member_uid"));
        String role = choice(row, "role", Set.of("owner", "manager", "employee"));
        String status = choice(row, "status", Set.of("active", "inactive", "suspended", "terminated", "archived"));
        choice(row, "location_scope", Set.of("organization", "assigned_locations"));
        var locations = array(row, "locations");
        Long primary = row.path("primary_location").isNull() ? null : positiveId(row.path("primary_location"), "id");
        if (primary != null && locations.stream().noneMatch(ref -> positiveId(ref, "id") == primary)) throw malformed();
        sql.update("""
            insert into directory_member(organization_id, member_uid, full_name, role, status,
                primary_location_id, is_removed, external_updated_at, source_payload)
            values (?, ?, ?, ?, ?, ?, false, ?::timestamptz, ?::jsonb)
            on conflict (organization_id, member_uid) do update set full_name=excluded.full_name,
                role=excluded.role, status=excluded.status, primary_location_id=excluded.primary_location_id,
                is_removed=false, external_updated_at=excluded.external_updated_at,
                source_payload=excluded.source_payload, synced_at=now()
            """, organization(), uid, text(row, "full_name"), role, status, primary,
            updatedAt(row), json.writeValueAsString(row));
        sql.update("delete from directory_member_location where organization_id=? and member_uid=?", organization(), uid);
        for (var ref : locations) {
            sql.update("""
                insert into directory_member_location(organization_id, member_uid, location_id)
                values (?, ?, ?) on conflict do nothing
                """, organization(), uid, positiveId(ref, "id"));
        }
    }

    void activeAssignments(JsonNode row) {
        UUID uid = uuid(text(row, "member_uid"));
        if (!"active".equals(text(row, "status"))) throw malformed();
        clearAssignments(uid);
        for (var ref : array(row, "locations")) {
            sql.update("""
                insert into directory_active_member_location(organization_id, member_uid, location_id)
                values (?, ?, ?) on conflict do nothing
                """, organization(), uid, positiveId(ref, "id"));
        }
    }

    private void clearAssignments(UUID uid) {
        sql.update("delete from directory_active_member_location where organization_id=? and member_uid=?",
            organization(), uid);
    }

    void remove(String resource, String uid) {
        if ("active_members".equals(resource)) {
            clearAssignments(uuid(uid));
        } else if ("members".equals(resource)) {
            var member = uuid(uid);
            sql.update("delete from directory_member_location where organization_id=? and member_uid=?", organization(), member);
            sql.update("""
                update directory_member set is_removed=true, primary_location_id=null, synced_at=now()
                where organization_id=? and member_uid=?
                """, organization(), member);
        } else {
            long location;
            try {
                location = Long.parseLong(uid);
                if (location <= 0) throw malformed();
            } catch (NumberFormatException error) { throw malformed(); }
            sql.update("""
                update directory_location set is_removed=true, synced_at=now()
                where organization_id=? and location_id=?
                """, organization(), location);
        }
        // Retain rows and original payloads: journals, authors and confirmations refer to them.
    }

    static long positiveId(JsonNode row, String field) {
        var value = row.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() <= 0) throw malformed();
        return value.asLong();
    }

    static UUID uuid(String value) {
        try {
            UUID uuid = UUID.fromString(value);
            if (!uuid.toString().equalsIgnoreCase(value)) throw malformed();
            return uuid;
        } catch (IllegalArgumentException error) { throw malformed(); }
    }

    private static String updatedAt(JsonNode row) {
        try {
            return Instant.parse(text(row, "updated_at")).toString();
        } catch (java.time.DateTimeException error) { throw malformed(); }
    }

    private static String choice(JsonNode row, String field, Set<String> choices) {
        String value = text(row, field);
        if (!choices.contains(value)) throw malformed();
        return value;
    }

    private long organization() { return properties.getOrganizationId(); }
}
