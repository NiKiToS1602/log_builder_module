package ru.clearbarn.logbuilder.access;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "clearbarn.oidc.enabled", havingValue = "true")
@EnableConfigurationProperties(OidcSettings.class)
class SignInConfiguration {
    @Bean
    ClearBarnClient clearBarnClient(OidcSettings settings, JsonMapper json) {
        var transport = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(transport);
        factory.setReadTimeout(Duration.ofSeconds(8));
        return new ClearBarnClient(settings, RestClient.builder().requestFactory(factory).build(), json);
    }

    @Bean
    WebMvcConfigurer authenticatedApi(ClearBarnClient client, JdbcTemplate sql) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(new SessionAccess(client, sql)).addPathPatterns("/api/**");
            }

            @Override
            public void addViewControllers(ViewControllerRegistry registry) {
                for (String path : new String[]{"/employees", "/locations", "/journals", "/journals/{id}", "/templates"}) {
                    registry.addViewController(path).setViewName("forward:/index.html");
                }
            }
        };
    }
}
