package ru.clearbarn.logbuilder.directory;

import java.net.URI;
import java.time.Duration;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties("clearbarn.directory")
public class DirectoryProperties {
    private URI baseUrl;
    private Long organizationId;
    private String issuer;
    private String clientId;
    private String clientSecret;
    private Duration connectTimeout = Duration.ofSeconds(5);
    private Duration readTimeout = Duration.ofSeconds(20);
    private int pageSize = 100;
    private int maxPages = 1000;

    void validate() {
        if (baseUrl == null || !"https".equalsIgnoreCase(baseUrl.getScheme()) || baseUrl.getHost() == null
                || baseUrl.getUserInfo() != null || baseUrl.getQuery() != null || baseUrl.getFragment() != null
                || !(baseUrl.getPath().isEmpty() || "/".equals(baseUrl.getPath()))) {
            throw new IllegalArgumentException("clearbarn.directory.base-url must be an HTTPS origin");
        }
        if (organizationId == null || organizationId <= 0 || blank(issuer)
                || blank(clientId) || clientId.length() > 128 || blank(clientSecret) || clientSecret.length() > 512) {
            throw new IllegalArgumentException("Directory organization-id, issuer and integration credentials are required");
        }
        if (pageSize < 1 || pageSize > 500 || maxPages < 1 || connectTimeout == null || readTimeout == null
                || connectTimeout.isNegative() || connectTimeout.isZero()
                || readTimeout.isNegative() || readTimeout.isZero()) {
            throw new IllegalArgumentException("Invalid directory pagination or timeout configuration");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
