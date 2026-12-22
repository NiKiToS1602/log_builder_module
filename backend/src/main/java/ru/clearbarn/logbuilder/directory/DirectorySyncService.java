package ru.clearbarn.logbuilder.directory;

import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import static ru.clearbarn.logbuilder.directory.DirectoryClient.*;
import static ru.clearbarn.logbuilder.directory.DirectoryStore.*;

public class DirectorySyncService {
    private final DirectoryClient client;
    private final DirectoryStore store;
    private final TransactionTemplate transactions;
    private final int maxPages;

    DirectorySyncService(DirectoryClient client, DirectoryStore store, TransactionTemplate transactions, int maxPages) {
        this.client = client;
        this.store = store;
        this.transactions = transactions;
        this.maxPages = maxPages;
    }

    /** All local rows and checkpoints commit together. HTTP failures leave the previous copy intact. */
    public boolean synchronize() {
        return Boolean.TRUE.equals(transactions.execute(tx -> {
            if (!store.lock()) return false;
            store.ensureOrganization();
            synchronize("locations");
            synchronize("members");
            synchronize("active_members");
            return true;
        }));
    }

    private void synchronize(String resource) {
        String cursor = store.checkpoint(resource);
        try {
            if (cursor == null) {
                snapshot(resource);
            } else {
                changes(resource, cursor);
            }
        } catch (DirectoryException error) {
            if (error.status() != 410 && !(error.status() == 400 && cursor != null)) throw error;
            // Expiry, retention gaps and invalidated signing keys require a fresh snapshot.
            snapshot(resource);
        }
    }

    private void snapshot(String resource) {
        var snapshot = "active_members".equals(resource) ? client.snapshot("members", false) : client.snapshot(resource);
        store.beginSnapshot(resource);
        var seen = new java.util.HashSet<String>();
        for (var row : snapshot.rows()) {
            String uid = rowId(resource, row);
            if (!seen.add(uid)) throw malformed();
            upsert(resource, row);
        }
        store.checkpoint(resource, snapshot.cursor());
    }

    private void changes(String resource, String cursor) {
        var seen = new java.util.HashSet<String>();
        seen.add(cursor);
        long sequence = -1;
        String entityType = "locations".equals(resource) ? "location" : "member";
        for (int page = 0; page < maxPages; page++) {
            var changes = client.changes(cursor);
            for (var event : changes.events()) {
                long current = positiveId(event, "sequence");
                if (current <= sequence || !entityType.equals(text(event, "entity_type"))) throw malformed();
                sequence = current;
                String uid = text(event, "entity_uid");
                switch (text(event, "operation")) {
                    case "upsert" -> {
                        var row = event.path("data");
                        String dataUid = rowId(resource, row);
                        if (!uid.equals(dataUid)) throw malformed();
                        upsert(resource, row);
                    }
                    case "remove" -> {
                        if (!event.path("data").isNull()) throw malformed();
                        store.remove(resource, uid);
                    }
                    default -> throw malformed();
                }
            }
            store.checkpoint(resource, changes.cursor());
            if (!changes.hasMore()) return;
            cursor = changes.cursor();
            if (!seen.add(cursor)) throw malformed();
        }
        throw new DirectoryException("Directory changes exceeded max-pages");
    }

    private static String rowId(String resource, JsonNode row) {
        return "locations".equals(resource) ? Long.toString(positiveId(row, "id")) : text(row, "member_uid");
    }

    private void upsert(String resource, JsonNode row) {
        if ("active_members".equals(resource)) {
            store.activeAssignments(row);
        } else if ("locations".equals(resource)) {
            store.location(row);
        } else {
            // A new location can appear between the independent snapshots. Resolve it via the real API.
            for (var ref : array(row, "locations")) {
                long id = positiveId(ref, "id");
                if (!store.hasLocation(id)) {
                    var location = client.location(id);
                    if (positiveId(location, "id") != id) throw malformed();
                    store.location(location);
                }
            }
            store.member(row);
        }
    }
}
