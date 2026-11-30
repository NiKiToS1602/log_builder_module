package ru.clearbarn.logbuilder.directory;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DirectoryConfigurationTests {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
        .withUserConfiguration(DirectoryConfiguration.class)
        .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
        .withBean(TransactionTemplate.class, () -> mock(TransactionTemplate.class))
        .withBean(JsonMapper.class, () -> JsonMapper.builder().build());

    @Test
    void localPreviewRequiresItsOwnLongRandomCredential() {
        var properties = DirectoryClientTests.properties(1);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> new LocalDirectoryPreview(properties, "short"));
        String token = "test-only-preview-credential-00000000000000";
        var preview = new LocalDirectoryPreview(properties, token);
        assertThat(preview.authenticate(null)).isNull();
        assertThat(preview.authenticate("Bearer wrong-token")).isNull();
        assertThat(preview.authenticate("Bearer " + token).organizationId()).isEqualTo(1L);
    }

    @Test
    void disabledIntegrationNeedsNoCredentialsAndCreatesNoClientOrScheduler() {
        context.run(application -> {
            assertThat(application).hasNotFailed();
            assertThat(application).doesNotHaveBean(DirectoryClient.class);
            assertThat(application).doesNotHaveBean(DirectoryConfiguration.DirectoryPoller.class);
        });
    }

    @Test
    void enabledIntegrationBindsSettingsAndStartsTheWorker() {
        context.withPropertyValues(
            "clearbarn.directory.enabled=true",
            "clearbarn.directory.base-url=https://admin.clear-barn.online",
            "clearbarn.directory.organization-id=7",
            "clearbarn.directory.issuer=https://id.clear-barn.online",
            "clearbarn.directory.client-id=test-client",
            "clearbarn.directory.client-secret=TEST-ONLY-SECRET",
            "clearbarn.directory.initial-delay=3600000"
        ).run(application -> {
            assertThat(application).hasNotFailed();
            assertThat(application).hasSingleBean(DirectoryClient.class);
            assertThat(application).hasSingleBean(DirectorySyncService.class);
            assertThat(application).hasSingleBean(DirectoryConfiguration.DirectoryPoller.class);
            assertThat(application.getBean(DirectoryProperties.class).getOrganizationId()).isEqualTo(7L);
        });
    }

    @Test
    void authorizationFailureStopsPollingUntilRestart() {
        var service = mock(DirectorySyncService.class);
        when(service.synchronize()).thenThrow(new DirectoryException(403, Duration.ZERO));
        var poller = new DirectoryConfiguration.DirectoryPoller(service);
        poller.poll();
        poller.poll();
        verify(service, times(1)).synchronize();
    }

    @Test
    void rateLimitAndServerErrorsDoNotCauseImmediateRetries() {
        for (int status : new int[]{429, 503}) {
            var service = mock(DirectorySyncService.class);
            when(service.synchronize()).thenThrow(new DirectoryException(status, Duration.ofMinutes(2)));
            var poller = new DirectoryConfiguration.DirectoryPoller(service);
            poller.poll();
            poller.poll();
            verify(service, times(1)).synchronize();
        }
    }
}
