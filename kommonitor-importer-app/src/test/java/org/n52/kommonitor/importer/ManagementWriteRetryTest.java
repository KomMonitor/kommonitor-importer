package org.n52.kommonitor.importer;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.n52.kommonitor.importer.api.handler.ApiExceptionHandler;
import org.n52.kommonitor.models.Error;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;

import static org.junit.jupiter.api.Assertions.*;

class ManagementWriteRetryTest {
    private static final String RECOVERY = "Data commit completed; OGC publication failed. "
            + "Reconcile with PUT /spatial-units/p1-unit/permissions.";

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void publicationFailureDoesNotReplayCreate(boolean primary) throws Exception {
        var posts = new AtomicInteger();
        var reads = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/management/spatial-units", exchange -> {
            try (exchange) {
                if ("GET".equals(exchange.getRequestMethod())) {
                    exchange.getResponseHeaders().set("Retry-After", "0");
                    exchange.sendResponseHeaders(reads.incrementAndGet() == 1 ? 503 : 200, -1);
                    return;
                }
                exchange.getRequestBody().readAllBytes();
                int attempt = posts.incrementAndGet();
                if (attempt == 1) {
                    byte[] error = ("{\"type\":\"OgcPublicationException\","
                            + "\"label\":\"OgcPublicationException\",\"message\":\"" + RECOVERY + "\"}")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.getResponseHeaders().set("Retry-After", "0");
                    exchange.sendResponseHeaders(503, error.length);
                    exchange.getResponseBody().write(error);
                } else {
                    exchange.sendResponseHeaders(500, -1);
                }
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/management";
            RestTemplate management = client(primary, url);
            var failure = assertThrows(HttpServerErrorException.class, () ->
                    management.postForEntity(url + "/spatial-units", "synthetic", String.class));
            assertEquals(1, posts.get(), "A non-idempotent create must be sent once");
            assertEquals(503, failure.getStatusCode().value());
            var result = new ApiExceptionHandler().handleKomMonitorManagementError(failure);
            assertEquals(503, result.getStatusCode().value());
            assertTrue(assertInstanceOf(Error.class, result.getBody()).getMessage().contains(RECOVERY));
            assertEquals(200, management.getForEntity(url + "/spatial-units", String.class).getStatusCode().value());
            assertEquals(2, reads.get(), "The existing retry for a transient read failure is preserved");
        } finally {
            server.stop(0);
        }
    }

    @org.junit.jupiter.api.Test
    void onlyAnExplicitCommitErrorIsReportedAsPostCommit() {
        var advice = new ApiExceptionHandler();
        var unavailable = new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE);
        assertEquals(500, advice.handleKomMonitorManagementError(unavailable).getStatusCode().value());

        byte[] conflict = """
                {"type":"ApiException","message":"GeoJSON CRS contradicts metadata.sridEPSG"}
                """.getBytes(StandardCharsets.UTF_8);
        var invalid = new HttpClientErrorException(HttpStatus.BAD_REQUEST, "", conflict, StandardCharsets.UTF_8);
        var result = advice.handleKomMonitorManagementError(invalid);
        assertEquals(400, result.getStatusCode().value());
        assertTrue(assertInstanceOf(Error.class, result.getBody()).getMessage().contains("contradicts"));
    }

    private RestTemplate client(boolean primary, String url) {
        var proxy = new GlobalProxyConfig();
        ReflectionTestUtils.setField(proxy, "dataManagementApiUrl", url);
        var builder = new RestTemplateBuilder();
        if (primary) {
            return proxy.restTemplate(builder);
        }
        var config = new KommonitorImporterConfiguration();
        config.setBuilder(builder);
        ReflectionTestUtils.setField(config, "globalProxyConfig", proxy);
        ReflectionTestUtils.setField(config, "keycloakEnabled", true);
        return config.configureDataAccessService();
    }
}
