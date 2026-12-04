package io.kestra.plugin.timefold;

import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.kestra.core.exceptions.KilledException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A WireMock server acts as the HTTP forward proxy. The target host is a plain
 * {@code http://} name that does not resolve, so a call can only succeed through the proxy.
 */
@KestraTest
class ProxyTest {
    private static final String JOB_ID = "job-abc-123";
    private static final String PATH = "/api/models/field-service-routing/v1/route-plans";
    private static final String USER = "proxy-user";
    private static final String PASSWORD = "proxy-secret";
    private static final String AUTH = "Basic " + Base64.getEncoder()
        .encodeToString((USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));

    @RegisterExtension
    static WireMockExtension proxyServer = WireMockExtension.newInstance().build();

    @Inject
    private RunContextFactory runContextFactory;

    @BeforeEach
    void stubProxy() {
        proxyServer.resetAll();
        proxyServer.stubFor(any(anyUrl()).atPriority(10)
            .willReturn(aResponse().withStatus(407).withHeader("Proxy-Authenticate", "Basic realm=\"test\"")));
    }

    private static MappingBuilder authed(MappingBuilder b) {
        return b.atPriority(1).withHeader("Proxy-Authorization", equalTo(AUTH));
    }

    private static ProxyConfiguration proxy(String password) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("localhost"))
            .port(Property.ofValue(proxyServer.getPort()))
            .username(Property.ofValue(USER))
            .password(Property.ofValue(password))
            .build();
    }

    private static Solve.SolveBuilder<?, ?> solve(ProxyConfiguration proxy) {
        return Solve.builder()
            .apiKey(Property.ofValue("test-api-key"))
            .model(Property.ofValue(TimefoldModel.FIELD_SERVICE_ROUTING))
            .baseUrl(Property.ofValue("http://timefold.test"))
            .proxy(proxy)
            .modelInput(Map.of("vehicles", List.of(Map.of("id", "Ann")), "visits", List.of()));
    }

    @Test
    void getDatasetThroughAuthenticatedProxy() throws Exception {
        proxyServer.stubFor(authed(get(urlEqualTo(PATH + "/" + JOB_ID)))
            .willReturn(okJson("{\"solverStatus\":\"SOLVING_COMPLETED\",\"score\":\"0hard/0soft\"}")));

        var task = GetDataset.builder()
            .apiKey(Property.ofValue("test-api-key"))
            .model(Property.ofValue(TimefoldModel.FIELD_SERVICE_ROUTING))
            .baseUrl(Property.ofValue("http://timefold.test"))
            .jobId(Property.ofValue(JOB_ID))
            .proxy(proxy(PASSWORD))
            .build();

        var output = task.run(runContextFactory.of());

        assertThat(output.getSolverStatus(), is("SOLVING_COMPLETED"));
        proxyServer.verify(getRequestedFor(urlEqualTo(PATH + "/" + JOB_ID))
            .withHeader("Proxy-Authorization", equalTo(AUTH))
            .withHeader("X-API-KEY", equalTo("test-api-key")));
    }

    @Test
    void solveWaitThroughAuthenticatedProxy() throws Exception {
        proxyServer.stubFor(authed(post(urlEqualTo(PATH))).willReturn(okJson("\"" + JOB_ID + "\"")));
        proxyServer.stubFor(authed(get(urlEqualTo(PATH + "/" + JOB_ID + "/metadata")))
            .willReturn(okJson("{\"solverStatus\":\"SOLVING_COMPLETED\",\"score\":\"0hard/-5soft\"}")));
        proxyServer.stubFor(authed(get(urlEqualTo(PATH + "/" + JOB_ID)))
            .willReturn(okJson("{\"solverStatus\":\"SOLVING_COMPLETED\",\"score\":\"0hard/-5soft\",\"modelOutput\":{\"routes\":[]}}")));

        var output = solve(proxy(PASSWORD))
            .wait(Property.ofValue(true))
            .pollInterval(Property.ofValue(Duration.ofMillis(500)))
            .build()
            .run(runContextFactory.of());

        assertThat(output.getJobId(), is(JOB_ID));
        assertThat(output.getScore(), is("0hard/-5soft"));
        assertThat(output.getUri(), notNullValue());
    }

    @Test
    void killCancelsJobThroughAuthenticatedProxy() throws Exception {
        proxyServer.stubFor(authed(post(urlEqualTo(PATH))).willReturn(okJson("\"" + JOB_ID + "\"")));
        proxyServer.stubFor(authed(get(urlEqualTo(PATH + "/" + JOB_ID + "/metadata")))
            .willReturn(okJson("{\"solverStatus\":\"SOLVING_ACTIVE\"}")));
        proxyServer.stubFor(authed(delete(urlEqualTo(PATH + "/" + JOB_ID))).willReturn(aResponse().withStatus(200)));

        var task = solve(proxy(PASSWORD))
            .wait(Property.ofValue(true))
            .pollInterval(Property.ofValue(Duration.ofMillis(500)))
            .build();

        var result = CompletableFuture.supplyAsync(() -> {
            try {
                task.run(runContextFactory.of());
                return null;
            } catch (Exception e) {
                return e;
            }
        });

        // Wait until the poll loop is running so kill() has a submitted job to cancel.
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (proxyServer.findAll(getRequestedFor(urlEqualTo(PATH + "/" + JOB_ID + "/metadata"))).isEmpty()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("poll loop never reached /metadata through the proxy");
            }
            Thread.sleep(50);
        }
        task.kill();

        assertThat(result.get(30, TimeUnit.SECONDS), instanceOf(KilledException.class));
        proxyServer.verify(deleteRequestedFor(urlEqualTo(PATH + "/" + JOB_ID))
            .withHeader("Proxy-Authorization", equalTo(AUTH)));
    }

    @Test
    void wrongCredentialsFail() {
        proxyServer.stubFor(authed(post(urlEqualTo(PATH))).willReturn(okJson("\"" + JOB_ID + "\"")));

        var task = solve(proxy("wrong-password")).build();

        assertThrows(Exception.class, () -> task.run(runContextFactory.of()));
        // The proxy must have been contacted (and rejected the request), not bypassed.
        proxyServer.verify(moreThanOrExactly(1), postRequestedFor(urlEqualTo(PATH)));
        proxyServer.verify(0, postRequestedFor(urlEqualTo(PATH)).withHeader("Proxy-Authorization", equalTo(AUTH)));
    }

    @Test
    void defaultTypeIsRejected() {
        var config = ProxyConfiguration.builder()
            .address(Property.ofValue("localhost"))
            .port(Property.ofValue(proxyServer.getPort()))
            .build();

        assertRejected(config, "proxy.type");
    }

    @Test
    void socksIsRejected() {
        var config = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.SOCKS))
            .address(Property.ofValue("localhost"))
            .port(Property.ofValue(proxyServer.getPort()))
            .build();

        assertRejected(config, "proxy.type");
    }

    @Test
    void missingPortIsRejected() {
        var config = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("localhost"))
            .build();

        assertRejected(config, "proxy.port");
    }

    @Test
    void usernameWithoutPasswordIsRejected() {
        var config = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("localhost"))
            .port(Property.ofValue(proxyServer.getPort()))
            .username(Property.ofValue(USER))
            .build();

        assertRejected(config, "proxy.password");
    }

    private void assertRejected(ProxyConfiguration config, String property) {
        var task = solve(config).build();

        var ex = assertThrows(IllegalArgumentException.class, () -> task.run(runContextFactory.of()));

        assertThat(ex.getMessage(), containsString(property));
        assertThat(ex.getMessage(), not(containsString(PASSWORD)));
        assertThat(proxyServer.getAllServeEvents(), empty());
    }
}
