package ru.clearbarn.logbuilder.access;

import com.nimbusds.oauth2.sdk.util.URLUtils;
import java.net.URI;
import java.util.Set;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties("clearbarn.oidc")
class OidcSettings {
    static final String CALLBACK = "/auth/clearbarn/callback";
    private static final Set<String> RESERVED = Set.of("state", "code", "error", "error_description", "error_uri");

    private String issuer;
    private String clientId;
    private String clientSecret;
    private String redirectUri;

    void validate() {
        try {
            URI origin = https(issuer);
            URI callback = https(redirectUri);
            if (!origin.getRawPath().isEmpty() || origin.getRawQuery() != null
                    || !CALLBACK.equals(callback.getRawPath())
                    || URLUtils.parseParameters(callback.getRawQuery() == null ? "" : callback.getRawQuery())
                        .keySet().stream().anyMatch(RESERVED::contains)
                    || !UUID.fromString(clientId).toString().equals(clientId)
                    || clientSecret == null || clientSecret.isBlank()) {
                throw new IllegalArgumentException();
            }
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Check ClearBarn OIDC issuer, client credentials and HTTPS callback");
        }
    }

    static URI https(String address) {
        URI uri = URI.create(address);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getFragment() != null) throw new IllegalArgumentException();
        return uri;
    }
}
