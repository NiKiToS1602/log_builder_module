package ru.clearbarn.logbuilder.acceptance;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

final class PostgresBackup {
    private PostgresBackup() {}

    static void verify(Path bin, Path work, EmbeddedPostgres source, EmbeddedPostgres target) throws Exception {
        var dump = work.resolve("pilot.dump");
        var script = work.resolve("restore.sql");
        run(bin, work, "pg_dump", "-w", "-Fc", "-h", "127.0.0.1", "-U", "postgres",
            "-p", String.valueOf(source.getPort()), "-d", "postgres", "-f", dump.toString());
        run(bin, work, "pg_restore", "--no-owner", "-f", script.toString(), dump.toString());
        // Newer clients add this session setting before the first object. PostgreSQL 14 lacks it.
        String sql = Files.readString(script);
        int start = sql.indexOf("CREATE ");
        assertTrue(start > 0);
        Files.writeString(script, sql.substring(0, start).replaceFirst("(?m)^SET transaction_timeout = 0;$", "")
            + sql.substring(start));
        run(bin, work, "psql", "-X", "-w", "-q", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1", "-U", "postgres",
            "-p", String.valueOf(target.getPort()), "-d", "postgres", "-f", script.toString());
        assertEquals(snapshot(source), snapshot(target));
    }

    private static Map<String, List<String>> snapshot(EmbeddedPostgres db) {
        var jdbc = new JdbcTemplate(db.getPostgresDatabase());
        var tables = jdbc.queryForList("select tablename from pg_tables where schemaname='public'", String.class);
        assertTrue(tables.contains("journal_entry"));
        var result = new TreeMap<String, List<String>>();
        for (String name : tables) {
            assertTrue(name.matches("[a-z_0-9]+"));
            result.put(name, jdbc.queryForList("select to_jsonb(t)::text from public.\"" + name + "\" t order by 1",
                String.class));
        }
        return result;
    }

    private static void run(Path bin, Path work, String tool, String... args) throws Exception {
        var command = new ArrayList<String>();
        command.add(bin.resolve(tool).toString());
        command.addAll(List.of(args));
        var log = work.resolve(tool + ".log");
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("PGCLIENTENCODING", "UTF8");
        var process = builder.start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), tool);
            assertEquals(0, process.exitValue(), () -> tool + " failed. See " + log);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
