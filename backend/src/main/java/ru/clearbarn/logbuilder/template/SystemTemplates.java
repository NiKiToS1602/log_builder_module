package ru.clearbarn.logbuilder.template;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.access.JournalAccess;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class SystemTemplates {
    public record Edition(UUID id, long version, String name, String description,
                          List<TemplateApi.TemplateColumn> columns) {}

    private final JdbcTemplate sql;
    private final JsonMapper json;

    SystemTemplates(JdbcTemplate sql, JsonMapper json) {
        this.sql = sql;
        this.json = json;
    }

    public List<Edition> list(JournalAccess access) {
        if (access == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Требуется вход.");
        return sql.query("""
            select id,version,name,description,columns::text from system_template_version
            order by name,id,version desc
            """, (rs, i) -> new Edition(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3),
            rs.getString(4), List.of(json.readValue(rs.getString(5), TemplateApi.TemplateColumn[].class))));
    }

    public void requireVersion(UUID id, long version) {
        var found = sql.queryForObject("""
            select exists(select from system_template_version where id=? and version=?)
            """, Boolean.class, id, version);
        if (!Boolean.TRUE.equals(found)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Версия системного шаблона недоступна.");
        }
    }
}
