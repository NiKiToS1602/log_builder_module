package ru.clearbarn.logbuilder.directory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import ru.clearbarn.logbuilder.access.JournalAccess;

/** Read-only preview credential, used solely by the loopback frontend server. */
@Component
@Profile("local")
@ConditionalOnProperty(name = "clearbarn.directory.local-preview.enabled", havingValue = "true")
class LocalDirectoryPreview {
    private final long organization;
    private final byte[] authorization;

    LocalDirectoryPreview(DirectoryProperties properties,
            @Value("${clearbarn.directory.local-preview.token:}") String token) {
        properties.validate();
        if (token.length() < 32) throw new IllegalArgumentException("Local preview requires a server-side random token");
        organization = properties.getOrganizationId();
        authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
    }

    JournalAccess authenticate(String header) {
        if (header == null || !MessageDigest.isEqual(authorization, header.getBytes(StandardCharsets.UTF_8))) return null;
        return new JournalAccess(organization, new UUID(0, 0), JournalAccess.Role.OWNER, Set.of());
    }
}
