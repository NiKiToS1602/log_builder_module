package ru.clearbarn.logbuilder.template;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import ru.clearbarn.logbuilder.model.template.JournalTemplate;

public final class TemplateApi {
    private TemplateApi() {
    }

    public record CreateTemplate(String name, String description, List<TemplateColumn> columns) {
    }

    public record UpdateTemplate(String name, String description, Long version, List<TemplateColumn> columns) {
    }

    public record TemplatePage(List<TemplateSummary> items, int page, int size, boolean hasNext) {
    }

    public record TemplateSummary(
        UUID id, String name, String description, String status, long version, Instant createdAt, Instant updatedAt
    ) {
        static TemplateSummary from(JournalTemplate template) {
            return new TemplateSummary(
                template.getKey().id(), template.getName(), template.getDescription(), template.getStatus(),
                template.getVersion(), template.getCreatedAt(), template.getUpdatedAt()
            );
        }
    }

    public record TemplateDetail(TemplateSummary template, List<TemplateColumn> columns) {
    }

    public record TemplateColumn(
        UUID id, Integer position, String name, String type, Boolean required, String placeholder,
        String fillMode, BigDecimal minValue, BigDecimal maxValue, String confirmationRule,
        String confirmationTiming, List<UUID> approverUids, String description, List<String> options
    ) {
    }
}
