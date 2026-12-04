package io.kestra.plugin.timefold;

import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.http.client.configurations.TimeoutConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

import java.net.Proxy;
import java.net.URI;
import java.time.Duration;

/**
 * Base class holding the connection and model-selection properties common to
 * all Timefold Platform tasks.
 */
@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
abstract class AbstractTimefoldTask extends Task {
    @Schema(
        title = "The Timefold Platform API key",
        description = "Sent as the `X-API-KEY` header on every request. Provide it via a secret, " +
            "for example `apiKey: \"{{ secret('TIMEFOLD_API_KEY') }}\"`. The key must have access " +
            "to the selected `model`."
    )
    @PluginProperty(secret = true, group = "connection")
    @NotNull
    protected Property<String> apiKey;

    @Schema(
        title = "The Timefold model to solve with",
        description = "Determines the REST resource the dataset is submitted to. " +
            "`FIELD_SERVICE_ROUTING` uses the `route-plans` endpoint and `EMPLOYEE_SCHEDULING` " +
            "uses the `schedules` endpoint."
    )
    @PluginProperty(group = "connection")
    @NotNull
    protected Property<TimefoldModel> model;

    @Schema(
        title = "Base URL of the Timefold Platform API",
        description = "Defaults to the Timefold managed cloud. Override this when running a " +
            "self-hosted Timefold deployment. The model and resource path segments are appended " +
            "automatically, so provide only the host, e.g. `https://app.timefold.ai`."
    )
    @PluginProperty(group = "connection")
    @NotNull
    @lombok.Builder.Default
    protected Property<String> baseUrl = Property.ofValue("https://app.timefold.ai");

    @Schema(
        title = "HTTP proxy used to reach the Timefold Platform",
        description = """
            Routes every call to the Timefold Platform, including the cancel request sent when the \
            execution is killed, through an HTTP proxy. Only HTTP proxies are supported, so \
            `type: HTTP` is required; `address` and `port` are required too. SOCKS is rejected \
            because it would silently bypass the proxy. `username` and `password` must be set \
            together; provide them via secrets, for example `password: "{{ secret('PROXY_PASSWORD') }}"`. \
            When `address` is empty, no proxy is used."""
    )
    @PluginProperty(group = "connection")
    @ToString.Exclude
    protected ProxyConfiguration proxy;

    /**
     * Renders the three connection properties shared by all tasks.
     */
    protected Connection renderConnection(RunContext runContext) throws Exception {
        String rApiKey = runContext.render(this.apiKey).as(String.class).orElseThrow();
        TimefoldModel rModel = runContext.render(this.model).as(TimefoldModel.class).orElseThrow();
        String rBaseUrl = runContext.render(this.baseUrl).as(String.class).orElse("https://app.timefold.ai");
        return new Connection(rApiKey, rModel, rBaseUrl);
    }

    /**
     * Builds an {@link HttpClient} with the standard Timefold Platform timeouts.
     * Callers must close it, typically via try-with-resources.
     */
    protected HttpClient buildHttpClient(RunContext runContext) throws Exception {
        validateProxy(runContext);
        HttpConfiguration configuration = HttpConfiguration.builder()
            .proxy(this.proxy)
            .timeout(TimeoutConfiguration.builder()
                .connectTimeout(Property.ofValue(Duration.ofSeconds(30)))
                .readIdleTimeout(Property.ofValue(Duration.ofSeconds(60)))
                .build())
            .build();
        return HttpClient.builder()
            .runContext(runContext)
            .configuration(configuration)
            .build();
    }

    private void validateProxy(RunContext runContext) throws Exception {
        if (this.proxy == null) {
            return;
        }
        var rAddress = runContext.render(this.proxy.getAddress()).as(String.class).orElse(null);
        if (rAddress == null || rAddress.isBlank()) {
            return;
        }
        var rType = runContext.render(this.proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
        if (rType != Proxy.Type.HTTP) {
            throw new IllegalArgumentException(
                "proxy.type must be HTTP when proxy.address is set (only HTTP proxies are supported); set `type: HTTP`");
        }
        if (runContext.render(this.proxy.getPort()).as(Integer.class).isEmpty()) {
            throw new IllegalArgumentException("proxy.port is required when proxy.address is set");
        }
        var hasUsername = runContext.render(this.proxy.getUsername()).as(String.class).isPresent();
        var hasPassword = runContext.render(this.proxy.getPassword()).as(String.class).isPresent();
        if (hasUsername && !hasPassword) {
            throw new IllegalArgumentException("proxy.password is required when proxy.username is set");
        }
        if (hasPassword && !hasUsername) {
            throw new IllegalArgumentException("proxy.username is required when proxy.password is set");
        }
    }

    /**
     * Returns a pre-configured request builder with the API key and Accept headers set.
     */
    protected static HttpRequest.HttpRequestBuilder baseRequest(String url, String apiKey) {
        return HttpRequest.builder()
            .uri(URI.create(url))
            .addHeader("X-API-KEY", apiKey)
            .addHeader("Accept", "application/json");
    }

    /**
     * Builds the collection URL for the given model,
     * e.g. {@code https://app.timefold.ai/api/models/field-service-routing/v1/route-plans}.
     */
    protected static String collectionUrl(String baseUrl, TimefoldModel model) {
        return String.format(
            "%s/api/models/%s/v1/%s",
            stripTrailingSlash(baseUrl),
            model.modelId(),
            model.resource()
        );
    }

    protected static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /**
     * Rendered values of the three connection properties.
     */
    public record Connection(String apiKey, TimefoldModel model, String baseUrl) {}
}
