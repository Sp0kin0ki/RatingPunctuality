package edu.rutmiit.enterprise.library.controller;

import com.fasterxml.jackson.annotation.JsonInclude;
import edu.rutmiit.enterprise.library.entity.Flight;
import edu.rutmiit.enterprise.library.service.FlightCatalog;
import edu.rutmiit.enterprise.library.service.RecommendationService;
import edu.rutmiit.enterprise.library.service.RecommendationService.DegradationReason;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/flights")
@RequiredArgsConstructor
public class FlightController {

    private static final Logger log = LoggerFactory.getLogger(FlightController.class);
    
    private final FlightCatalog flightCatalog;
    private final RecommendationService recommendationService;

    @GetMapping
    public List<Flight> getAllFlights() {
        log.info("Fetching all flights");
        return flightCatalog.list();
    }
    
    @GetMapping("/{id}/recommendations")
    public FlightRecommendations getFlightWithRecommendations(@PathVariable Long id) {
        log.info("Fetching flight {} with recommendations", id);
        
        Flight flight = flightCatalog.get(id);
        
        // Вызов сервиса рекомендаций
        UUID flightUuid = UUID.nameUUIDFromBytes(id.toString().getBytes(StandardCharsets.UTF_8));
        var result = recommendationService.getRecommendations(flightUuid);

        return new FlightRecommendations(
            flight, result.recommendations(), result.degradationReason() != null, result.degradationReason()
        );
    }

    public record FlightRecommendations(
            Flight flight,
            Map<String, Object> recommendations,
            boolean degraded,
            @JsonInclude(JsonInclude.Include.NON_NULL) DegradationReason degradationReason) {}

    @GetMapping("/{id}")
    public Flight getFlightById(@PathVariable Long id) {
        log.info("Fetching flight {}", id);
        return flightCatalog.get(id);
    }

    @PostMapping
    @PreAuthorize("hasRole('EDITOR')")
    @ResponseStatus(HttpStatus.CREATED)
    public Flight createFlight(@RequestBody Flight flight) {
        log.info("Creating flight: {}", flight.getFlightNumber());
        return flightCatalog.create(flight);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('EDITOR')")
    public Flight updateFlight(@PathVariable Long id, @RequestBody Flight updatedFlight) {
        log.info("Updating flight {}", id);
        return flightCatalog.update(id, updatedFlight);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('EDITOR')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteFlight(@PathVariable Long id) {
        log.info("Deleting flight {}", id);
        flightCatalog.delete(id);
    }
}
