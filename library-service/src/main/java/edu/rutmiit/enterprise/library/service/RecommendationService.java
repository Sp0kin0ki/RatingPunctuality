package edu.rutmiit.enterprise.library.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

@Service
public class RecommendationService {

    private static final Logger log = LoggerFactory.getLogger(RecommendationService.class);
    private static final ParameterizedTypeReference<Map<String, Object>> RESPONSE_TYPE =
            new ParameterizedTypeReference<>() {};

    private final RestClient recommendationRestClient;
    private final CircuitBreaker circuitBreaker;
    private final Bulkhead bulkhead;
    private final MeterRegistry metrics;

    public RecommendationService(
            RestClient recommendationRestClient,
            MeterRegistry metrics,
            @Value("${recommendation.protection.open-wait}") Duration openWait,
            @Value("${recommendation.protection.max-concurrent-calls}") int maxConcurrentCalls) {
        this.recommendationRestClient = recommendationRestClient;
        this.metrics = metrics;
        this.circuitBreaker = CircuitBreaker.of("recommendations", CircuitBreakerConfig.custom()
                .slidingWindowSize(5)
                .minimumNumberOfCalls(3)
                .failureRateThreshold(50)
                .waitDurationInOpenState(openWait)
                .permittedNumberOfCallsInHalfOpenState(1)
                .ignoreException(error -> !isUpstreamUnavailable(error))
                .build());
        this.bulkhead = Bulkhead.of("recommendations", BulkheadConfig.custom()
                .maxConcurrentCalls(maxConcurrentCalls)
                .maxWaitDuration(Duration.ZERO)
                .build());

        for (CircuitBreaker.State state : CircuitBreaker.State.values()) {
            Gauge.builder("flight.recommendations.breaker.state", circuitBreaker,
                            breaker -> breaker.getState() == state ? 1 : 0)
                    .tag("state", state.name())
                    .register(metrics);
        }
        Gauge.builder("flight.recommendations.bulkhead.available", bulkhead,
                        limiter -> limiter.getMetrics().getAvailableConcurrentCalls())
                .register(metrics);
        circuitBreaker.getEventPublisher().onStateTransition(event -> {
            var transition = event.getStateTransition();
            metrics.counter("flight.recommendations.breaker.transitions",
                    "from", transition.getFromState().name(), "to", transition.getToState().name()).increment();
            log.info("Recommendation circuit breaker transition {}", transition);
        });
    }

    public Result getRecommendations(UUID flightId) {
        try {
            Map<String, Object> recommendations = bulkhead.executeSupplier(
                    () -> circuitBreaker.executeSupplier(() -> fetchRecommendations(flightId)));
            metrics.counter("flight.recommendations.results", "outcome", "SUCCESS").increment();
            return new Result(recommendations, null);
        } catch (BulkheadFullException error) {
            return degraded(DegradationReason.CAPACITY_LIMIT);
        } catch (CallNotPermittedException error) {
            return degraded(DegradationReason.CIRCUIT_OPEN);
        } catch (HttpClientErrorException error) {
            throw new ResponseStatusException(error.getStatusCode(), "Recommendation service rejected the request", error);
        } catch (RestClientException error) {
            if (isUpstreamUnavailable(error)) {
                return degraded(DegradationReason.UPSTREAM_UNAVAILABLE);
            }
            throw error;
        }
    }

    private Map<String, Object> fetchRecommendations(UUID flightId) {
        Map<String, Object> recommendations = recommendationRestClient.get()
                .uri("/internal/recommendations/{flightId}", flightId)
                .retrieve()
                .body(RESPONSE_TYPE);
        return recommendations == null ? Map.of() : recommendations;
    }

    private Result degraded(DegradationReason reason) {
        metrics.counter("flight.recommendations.results", "outcome", reason.name()).increment();
        return new Result(Map.of(), reason);
    }

    private static boolean isUpstreamUnavailable(Throwable error) {
        if (error instanceof ResourceAccessException || error instanceof HttpServerErrorException) {
            return true;
        }
        if (error instanceof RestClientException clientError) {
            Throwable cause = clientError.getMostSpecificCause();
            return cause instanceof IOException && !(cause instanceof JsonProcessingException);
        }
        return false;
    }

    public record Result(Map<String, Object> recommendations, DegradationReason degradationReason) {}

    public enum DegradationReason {
        UPSTREAM_UNAVAILABLE, CIRCUIT_OPEN, CAPACITY_LIMIT
    }
}
