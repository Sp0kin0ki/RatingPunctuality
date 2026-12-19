package edu.rutmiit.enterprise.events;

import java.time.Instant;
import java.util.UUID;

public record FlightCreated(
        UUID eventId,
        String eventType,
        int eventVersion,
        Instant occurredAt,
        Data data) {

    public static final String TYPE = "flight.created";
    public static final int VERSION = 1;
    public static final String EXCHANGE = "flights.domain.v1";
    public static final String ROUTING_KEY = "flight.created.v1";

    public record Data(long flightId, String flightNumber, String departureAirport, String arrivalAirport) {}
}
