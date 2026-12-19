package edu.rutmiit.enterprise.library.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.rutmiit.enterprise.events.FlightCreated;
import edu.rutmiit.enterprise.library.entity.Airport;
import edu.rutmiit.enterprise.library.entity.Flight;
import edu.rutmiit.enterprise.library.repository.AirportRepository;
import edu.rutmiit.enterprise.library.repository.FlightRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class FlightCatalog {

    private final FlightRepository flights;
    private final AirportRepository airports;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public List<Flight> list() {
        return flights.findAll(Sort.by("id"));
    }

    public Flight get(long id) {
        return flights.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Flight not found"));
    }

    @Transactional
    public Flight create(Flight request) {
        validateFlightNumber(request.getFlightNumber());
        if (request.getScheduledDeparture() == null || request.getScheduledArrival() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Scheduled departure and arrival are required");
        }

        request.setId(null);
        request.setDepartureAirport(resolveAirport(request.getDepartureAirport()));
        request.setArrivalAirport(resolveAirport(request.getArrivalAirport()));
        if (request.getStatus() == null) {
            request.setStatus("SCHEDULED");
        }
        if (request.getDelayMinutes() == null) {
            request.setDelayMinutes(0);
        }
        Flight flight = save(request);

        var data = new FlightCreated.Data(flight.getId(), flight.getFlightNumber(),
                flight.getDepartureAirport().getCode(), flight.getArrivalAirport().getCode());
        var event = new FlightCreated(UUID.randomUUID(), FlightCreated.TYPE, FlightCreated.VERSION, Instant.now(), data);
        try {
            jdbc.update("""
                    INSERT INTO flight_catalog.outbox_events (event_id, event_type, payload, occurred_at)
                    VALUES (?, ?, ?, ?)
                    """, event.eventId(), event.eventType(), json.writeValueAsString(event),
                    OffsetDateTime.ofInstant(event.occurredAt(), ZoneOffset.UTC));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not serialize flight creation event", error);
        }
        return flight;
    }

    @Transactional
    public Flight update(long id, Flight request) {
        validateFlightNumber(request.getFlightNumber());
        Flight flight = get(id);
        flight.setFlightNumber(request.getFlightNumber());
        flight.setStatus(request.getStatus());
        return save(flight);
    }

    @Transactional
    public void delete(long id) {
        flights.deleteById(id);
    }

    private Airport resolveAirport(Airport airport) {
        if (airport == null || airport.getId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Airport ID is required");
        }
        return airports.findById(airport.getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown airport"));
    }

    private static void validateFlightNumber(String flightNumber) {
        if (flightNumber == null || flightNumber.isBlank() || flightNumber.length() > 255) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flight number must contain 1 to 255 characters");
        }
    }

    private Flight save(Flight flight) {
        if (flight.getStatus() != null && flight.getStatus().length() > 50) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Flight status is too long");
        }
        try {
            return flights.saveAndFlush(flight);
        } catch (DataIntegrityViolationException error) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Flight conflicts with existing data", error);
        }
    }
}
