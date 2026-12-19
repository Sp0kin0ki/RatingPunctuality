package edu.rutmiit.enterprise.library;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import edu.rutmiit.enterprise.library.entity.Flight;
import edu.rutmiit.enterprise.library.service.FlightCatalog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.when;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;
import static org.springframework.http.HttpMethod.GET;

@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration",
        "flight.events.relay.enabled=false",
        "management.server.port=0",
        "management.tracing.enabled=false",
        "recommendation.http.read-timeout=3s",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost/test-issuer",
        "spring.security.oauth2.client.registration.recommendation-client.provider=resilience-test",
        "spring.security.oauth2.client.registration.recommendation-client.client-id=test-flight-service",
        "spring.security.oauth2.client.registration.recommendation-client.client-secret=test-secret",
        "spring.security.oauth2.client.registration.recommendation-client.authorization-grant-type=client_credentials"
})
class RecommendationResilienceTest {

    private static final String RECOMMENDATIONS = "/api/flights/1/recommendations";
    private static final AtomicInteger upstreamCalls = new AtomicInteger();
    private static final AtomicInteger tokenCalls = new AtomicInteger();
    private static final ExecutorService upstreamWorkers = Executors.newVirtualThreadPerTaskExecutor();
    private static final HttpServer upstream = startUpstream();
    private static volatile int upstreamStatus = 200;
    private static volatile Hold hold;

    @Autowired
    private TestRestTemplate http;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @MockitoBean
    private FlightCatalog flightCatalog;

    @LocalManagementPort
    private int managementPort;

    @DynamicPropertySource
    static void upstreamProperties(DynamicPropertyRegistry registry) {
        registry.add("recommendation.service.url", RecommendationResilienceTest::upstreamUrl);
        registry.add("spring.security.oauth2.client.provider.resilience-test.token-uri", () -> upstreamUrl() + "/token");
    }

    @AfterAll
    static void stopUpstream() {
        upstream.stop(0);
        upstreamWorkers.shutdownNow();
    }

    @Test
    void isolatesTimeOutAndRecoversWhileKeepingClientErrorsVisible() throws Exception {
        var flight = new Flight();
        flight.setId(1L);
        when(flightCatalog.get(1L)).thenReturn(flight);
        when(jwtDecoder.decode("valid-token")).thenReturn(Jwt.withTokenValue("valid-token")
                .header("alg", "RS256")
                .subject("test-user")
                .build());

        assertSuccess(authenticatedGet(RECOMMENDATIONS));
        assertThat(tokenCalls.get()).isEqualTo(1);
        assertState("CLOSED");

        upstreamStatus = 403;
        var forbidden = authenticatedGet(RECOMMENDATIONS);
        assertThat(forbidden.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(forbidden.getBody().has("degraded")).isFalse();
        assertState("CLOSED");

        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            hold = new Hold(2);
            int callsBeforeHold = upstreamCalls.get();
            var first = callers.submit(() -> authenticatedGet(RECOMMENDATIONS));
            var second = callers.submit(() -> authenticatedGet(RECOMMENDATIONS));
            try {
                assertThat(hold.arrived.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(metric("flight.recommendations.bulkhead.available")).isZero();
                assertDegraded(authenticatedGet(RECOMMENDATIONS), "CAPACITY_LIMIT");
                assertThat(upstreamCalls.get()).isEqualTo(callsBeforeHold + 2);
                assertThat(authenticatedGet("/api/airports").getStatusCode()).isEqualTo(HttpStatus.OK);
                assertState("CLOSED");
            } finally {
                upstreamStatus = 200;
                hold.release.countDown();
                hold = null;
            }
            assertSuccess(first.get(5, TimeUnit.SECONDS));
            assertSuccess(second.get(5, TimeUnit.SECONDS));
        }
        assertThat(metric("flight.recommendations.bulkhead.available")).isEqualTo(2);
        assertThat(metric("flight.recommendations.results?tag=outcome:CAPACITY_LIMIT")).isEqualTo(1);

        hold = new Hold(1);
        try {
            assertDegraded(authenticatedGet(RECOMMENDATIONS), "UPSTREAM_UNAVAILABLE");
            assertThat(hold.arrived.getCount()).isZero();
        } finally {
            hold.release.countDown();
            hold = null;
        }
        upstreamStatus = 503;
        assertDegraded(authenticatedGet(RECOMMENDATIONS), "UPSTREAM_UNAVAILABLE");
        assertDegraded(authenticatedGet(RECOMMENDATIONS), "UPSTREAM_UNAVAILABLE");
        assertState("OPEN");
        assertThat(metric("flight.recommendations.results?tag=outcome:UPSTREAM_UNAVAILABLE")).isEqualTo(3);

        int callsBeforeOpen = upstreamCalls.get();
        assertDegraded(authenticatedGet(RECOMMENDATIONS), "CIRCUIT_OPEN");
        assertThat(metric("flight.recommendations.results?tag=outcome:CIRCUIT_OPEN")).isEqualTo(1);
        assertThat(authenticatedGet("/api/airports").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(authenticatedGet("/api/flights/1").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(http.getForEntity("/actuator/metrics", JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(http.getForEntity(RECOMMENDATIONS, JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(authenticatedGet("/api/flights/invalid/recommendations").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(upstreamCalls.get()).isEqualTo(callsBeforeOpen);

        upstreamStatus = 200;
        hold = new Hold(1);
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var probe = callers.submit(() -> {
                // Calls before the OPEN wait elapses receive the fallback. The first
                // admitted call stays at the upstream until the test observes HALF_OPEN.
                await().atMost(Duration.ofSeconds(10)).untilAsserted(
                        () -> assertSuccess(authenticatedGet(RECOMMENDATIONS)));
            });
            try {
                assertThat(hold.arrived.await(9, TimeUnit.SECONDS)).isTrue();
                assertState("HALF_OPEN");
                assertThat(upstreamCalls.get()).isEqualTo(callsBeforeOpen + 1);
            } finally {
                hold.release.countDown();
                hold = null;
            }
            probe.get(5, TimeUnit.SECONDS);
        }
        assertState("CLOSED");
        assertSuccess(authenticatedGet(RECOMMENDATIONS));
        assertThat(metric("flight.recommendations.breaker.transitions?tag=from:CLOSED&tag=to:OPEN")).isEqualTo(1);
        assertThat(metric("flight.recommendations.breaker.transitions?tag=from:OPEN&tag=to:HALF_OPEN")).isEqualTo(1);
        assertThat(metric("flight.recommendations.breaker.transitions?tag=from:HALF_OPEN&tag=to:CLOSED")).isEqualTo(1);
    }

    private ResponseEntity<JsonNode> authenticatedGet(String path) {
        var headers = new HttpHeaders();
        headers.setBearerAuth("valid-token");
        return http.exchange(path, GET, new HttpEntity<>(headers), JsonNode.class);
    }

    private void assertState(String state) {
        assertThat(metric("flight.recommendations.breaker.state?tag=state:" + state)).isEqualTo(1);
    }

    private double metric(String metric) {
        var response = http.getForEntity(
                "http://127.0.0.1:" + managementPort + "/actuator/metrics/" + metric, JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody().path("measurements").get(0).path("value").asDouble();
    }

    private static void assertSuccess(ResponseEntity<JsonNode> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var body = response.getBody();
        assertThat(body.path("degraded").asBoolean(true)).isFalse();
        assertThat(body.has("degradationReason")).isFalse();
        assertThat(body.path("recommendations").path("recommendations").get(0).asText()).isEqualTo("SU123");
    }

    private static void assertDegraded(ResponseEntity<JsonNode> response, String reason) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var body = response.getBody();
        assertThat(body.path("flight").path("id").asLong()).isEqualTo(1);
        assertThat(body.path("recommendations").isEmpty()).isTrue();
        assertThat(body.path("degraded").asBoolean()).isTrue();
        assertThat(body.path("degradationReason").asText()).isEqualTo(reason);
    }

    private static String upstreamUrl() {
        return "http://127.0.0.1:" + upstream.getAddress().getPort();
    }

    private static HttpServer startUpstream() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(upstreamWorkers);
            server.createContext("/token", exchange -> {
                tokenCalls.incrementAndGet();
                respond(exchange, 200, """
                        {"access_token":"local-service-token","token_type":"Bearer","expires_in":300}
                        """);
            });
            server.createContext("/internal/recommendations/", exchange -> {
                upstreamCalls.incrementAndGet();
                if (!"Bearer local-service-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    respond(exchange, 401, "{}");
                    return;
                }
                Hold currentHold = hold;
                if (currentHold != null) {
                    currentHold.arrived.countDown();
                    try {
                        currentHold.release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        exchange.close();
                        return;
                    }
                }
                respond(exchange, upstreamStatus, """
                        {"recommendations":["SU123"]}
                        """);
            });
            server.start();
            return server;
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] response = body.getBytes(StandardCharsets.UTF_8);
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private record Hold(CountDownLatch arrived, CountDownLatch release) {
        Hold(int calls) {
            this(new CountDownLatch(calls), new CountDownLatch(1));
        }
    }
}
