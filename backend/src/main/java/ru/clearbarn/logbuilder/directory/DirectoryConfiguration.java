package ru.clearbarn.logbuilder.directory;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "clearbarn.directory.enabled", havingValue = "true")
@EnableConfigurationProperties(DirectoryProperties.class)
@EnableScheduling
class DirectoryConfiguration {
    @Bean
    DirectoryClient directoryClient(DirectoryProperties properties, JsonMapper json) {
        return new DirectoryClient(properties, json);
    }

    @Bean
    DirectorySyncService directorySyncService(DirectoryClient client, DirectoryProperties properties,
            JdbcTemplate sql, JsonMapper json, TransactionTemplate transactions) {
        return new DirectorySyncService(client, new DirectoryStore(sql, json, properties),
            transactions, properties.getMaxPages());
    }

    @Bean
    DirectoryPoller directoryPoller(DirectorySyncService service) {
        return new DirectoryPoller(service);
    }

    static class DirectoryPoller {
        private static final Logger log = LoggerFactory.getLogger(DirectoryPoller.class);
        private final DirectorySyncService service;
        private Instant retryAt = Instant.MIN;
        private int failures;
        private boolean stopped;

        DirectoryPoller(DirectorySyncService service) { this.service = service; }

        @Scheduled(fixedDelayString = "${clearbarn.directory.poll-delay:60000}",
            initialDelayString = "${clearbarn.directory.initial-delay:10000}")
        public synchronized void poll() {
            if (stopped || Instant.now().isBefore(retryAt)) return;
            try {
                if (service.synchronize()) {
                    failures = 0;
                    log.info("Directory synchronization completed");
                }
            } catch (DirectoryException error) {
                if (error.status() == 401 || error.status() == 403) {
                    stopped = true;
                    log.error("Directory synchronization stopped (HTTP {}); check integration access and restart",
                        error.status());
                } else {
                    postpone(error.retryAfter());
                    log.warn("Directory synchronization deferred (HTTP {}); previous local copy retained", error.status());
                }
            } catch (RuntimeException error) {
                postpone(Duration.ZERO);
                // Never log SQL values, private DTOs or nested HTTP exceptions.
                log.error("Directory synchronization rolled back; check database and integration configuration");
            }
        }

        private void postpone(Duration retryAfter) {
            failures = Math.min(failures + 1, 5);
            var backoff = Duration.ofSeconds(Math.min(900, 30L << failures));
            var wait = retryAfter.compareTo(backoff) > 0 ? retryAfter : backoff;
            try {
                retryAt = Instant.now().plus(wait).plusSeconds(ThreadLocalRandom.current().nextLong(1, 6));
            } catch (java.time.DateTimeException | ArithmeticException error) {
                stopped = true;
            }
        }
    }
}
