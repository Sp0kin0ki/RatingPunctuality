package edu.rutmiit.enterprise.gateway.filter;

import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RequestIdFilterTest {

    private static final String REQUEST_ID = "X-Request-ID";
    private final RequestIdFilter filter = new RequestIdFilter();

    @Test
    void preservesTheIncomingIdOnceWhenTheDownstreamServiceEchoesIt() {
        String requestId = UUID.randomUUID().toString();
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/flights").header(REQUEST_ID, requestId).build());

        filter.filter(exchange, routed -> {
            assertThat(routed.getRequest().getHeaders().get(REQUEST_ID)).containsExactly(requestId);
            routed.getResponse().getHeaders().add(REQUEST_ID, requestId);
            return routed.getResponse().setComplete();
        }).block(Duration.ofSeconds(2));

        assertThat(exchange.getResponse().getHeaders().get(REQUEST_ID)).containsExactly(requestId);
    }

    @Test
    void replacesAnInvalidIdAndReturnsTheSameIdThatWasForwarded() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/flights").header(REQUEST_ID, "invalid").build());
        AtomicReference<String> forwardedId = new AtomicReference<>();

        filter.filter(exchange, routed -> {
            String requestId = routed.getRequest().getHeaders().getFirst(REQUEST_ID);
            assertThat(requestId).isNotNull().isEqualTo(UUID.fromString(requestId).toString());
            assertThat(routed.getRequest().getHeaders().get(REQUEST_ID)).containsExactly(requestId);
            forwardedId.set(requestId);
            routed.getResponse().getHeaders().add(REQUEST_ID, requestId);
            return routed.getResponse().setComplete();
        }).block(Duration.ofSeconds(2));

        assertThat(exchange.getResponse().getHeaders().get(REQUEST_ID)).containsExactly(forwardedId.get());
    }
}
