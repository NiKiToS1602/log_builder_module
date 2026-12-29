package ru.clearbarn.logbuilder.journal;

import jakarta.persistence.LockModeType;
import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.clearbarn.logbuilder.access.JournalAccess;
import ru.clearbarn.logbuilder.directory.BranchTimeZones;
import ru.clearbarn.logbuilder.model.journal.Journal;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class HistoryService {
    private final BranchTimeZones zones;
    private final JournalStore journals;
    private final HistoryStore history;

    HistoryService(BranchTimeZones zones, JournalStore journals, HistoryStore history) {
        this.zones = zones;
        this.journals = journals;
        this.history = history;
    }

    HistoryApi.Page list(JournalAccess access, UUID journalId, HistoryApi.Filter filter, int limit, String cursor) {
        var journal = find(access, journalId, filter);
        if (limit < 1 || limit > 100) throw badRequest("Размер страницы должен быть от 1 до 100.");
        return history.page(journal, filter, limit, HistoryStore.Cursor.parse(cursor),
            zones.zone(access, journal.getLocationId()));
    }

    byte[] export(JournalAccess access, UUID journalId, HistoryApi.Filter filter, String format) throws IOException {
        var journal = find(access, journalId, filter);
        var zone = zones.zone(access, journal.getLocationId());
        var layout = new HistoryLayout(journal.getName(), journals.columns(journal), zone);
        try (HistoryReport report = "pdf".equals(format) ? new PdfHistoryReport() : new ExcelHistoryReport()) {
            report.start(layout.title(), layout.headers());
            HistoryStore.Cursor cursor = null;
            do {
                var page = history.page(journal, filter, 100, cursor, zone);
                for (var event : page.items()) report.row(layout.values(event));
                cursor = HistoryStore.Cursor.parse(page.nextCursor());
                history.clearBatch();
            } while (cursor != null);
            return report.finish();
        }
    }

    private Journal find(JournalAccess access, UUID journalId, HistoryApi.Filter filter) {
        var journal = journals.find(access, journalId, LockModeType.NONE);
        if (filter.locationId() != null && !filter.locationId().equals(journal.getLocationId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Журнал недоступен в этом филиале.");
        }
        for (var date : new LocalDate[]{filter.from(), filter.to()}) {
            if (date != null && (date.getYear() < 1 || date.getYear() > 9999)) {
                throw badRequest("Ожидается дата в формате ГГГГ-ММ-ДД.");
            }
        }
        if (filter.from() != null && filter.to() != null && filter.from().isAfter(filter.to())) {
            throw badRequest("Начало периода позже его окончания.");
        }
        if (filter.eventType() != null && !List.of("entry_created", "entry_confirmed", "entry_corrected").contains(filter.eventType())) {
            throw badRequest("Неизвестный тип события.");
        }
        return journal;
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
