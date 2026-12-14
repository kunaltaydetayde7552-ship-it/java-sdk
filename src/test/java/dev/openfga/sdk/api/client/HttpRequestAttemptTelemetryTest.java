package dev.openfga.sdk.api.client;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import dev.openfga.sdk.api.configuration.ClientConfiguration;
import dev.openfga.sdk.constants.FgaConstants;
import dev.openfga.sdk.telemetry.Metrics;
import dev.openfga.sdk.telemetry.Telemetry;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HttpRequestAttemptTelemetryTest {
    private WireMockServer wireMockServer;
    private ApiClient apiClient;
    private ClientConfiguration configuration;
    private Telemetry telemetry;
    private Metrics metrics;

    @BeforeEach
    void setUp() {
        wireMockServer = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        wireMockServer.start();
        configuration = new ClientConfiguration()
                .apiUrl("http://localhost:" + wireMockServer.port())
                .maxRetries(2)
                .minimumRetryDelay(Duration.ofMillis(1));
        apiClient = new ApiClient();
        telemetry = mock(Telemetry.class);
        metrics = mock(Metrics.class);
        when(telemetry.metrics()).thenReturn(metrics);
    }

    @AfterEach
    void tearDown() {
        wireMockServer.stop();
    }

    @Test
    void recordsRequestDurationForNonRetryableHttpFailure() throws Exception {
        wireMockServer.stubFor(get(urlEqualTo("/test"))
                .willReturn(aResponse().withStatus(400).withBody("{\"code\":\"validation_error\",\"message\":\"bad\"}")));

        assertFailure(newAttempt(), "/test");

        verify(metrics).requestDuration(anyDouble(), any());
        verify(metrics, never()).queryDuration(anyDouble(), any());
    }

    @Test
    void recordsDurationOnceAfterRetrySucceeds() throws Exception {
        wireMockServer.stubFor(get(urlEqualTo("/test"))
                .inScenario("retry")
                .whenScenarioStateIs("Started")
                .willReturn(aResponse().withStatus(500).withBody("{\"code\":\"internal_error\",\"message\":\"retry\"}"))
                .willSetStateTo("success"));
        wireMockServer.stubFor(get(urlEqualTo("/test"))
                .inScenario("retry")
                .whenScenarioStateIs("success")
                .willReturn(aResponse().withStatus(200)
                        .withHeader(FgaConstants.QUERY_DURATION_HEADER_NAME, "12.5")
                        .withBody("")));

        newAttempt().attemptHttpRequest().get();

        verify(metrics, times(1)).requestDuration(anyDouble(), any());
        verify(metrics, times(1)).queryDuration(eq(12.5), any());
    }

    @Test
    void recordsTerminalMetricsOnceWhenRetriesAreExhausted() throws Exception {
        wireMockServer.stubFor(get(urlEqualTo("/test"))
                .willReturn(aResponse().withStatus(500)
                        .withHeader(FgaConstants.QUERY_DURATION_HEADER_NAME, "7.25")
                        .withBody("{\"code\":\"internal_error\",\"message\":\"failed\"}")));

        assertFailure(newAttempt(), "/test");

        verify(metrics, times(1)).requestDuration(anyDouble(), any());
        verify(metrics, times(1)).queryDuration(eq(7.25), any());
        wireMockServer.verify(3, getRequestedFor(urlEqualTo("/test")));
    }

    @Test
    void recordsRequestDurationWhenNetworkRetriesAreExhausted() throws Exception {
        wireMockServer.stop();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(java.net.URI.create("http://localhost:" + wireMockServer.port() + "/test"))
                .GET()
                .build();

        HttpRequestAttempt<Void> attempt = new HttpRequestAttempt<>(
                request, "test", Void.class, apiClient, configuration, telemetry);
        try {
            attempt.attemptHttpRequest().get();
        } catch (ExecutionException expected) {
            // Expected after the bounded network retries.
        }

        verify(metrics).requestDuration(anyDouble(), any());
        verify(metrics, never()).queryDuration(anyDouble(), any());
    }

    private HttpRequestAttempt<Void> newAttempt() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(java.net.URI.create("http://localhost:" + wireMockServer.port() + "/test"))
                .GET()
                .build();
        return new HttpRequestAttempt<>(request, "test", Void.class, apiClient, configuration, telemetry);
    }

    private void assertFailure(HttpRequestAttempt<Void> attempt, String path) throws Exception {
        try {
            attempt.attemptHttpRequest().get();
            throw new AssertionError("expected request to fail");
        } catch (ExecutionException expected) {
            // Expected terminal HTTP error.
        }
    }
}
