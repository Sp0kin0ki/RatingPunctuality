package edu.rutmiit.enterprise.recommendation.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.rutmiit.enterprise.events.FlightCreated;
import edu.rutmiit.enterprise.recommendation.config.FlightEventQueues;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

@Component
@RequiredArgsConstructor
public class FlightCreatedListener {

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    @RabbitListener(queues = FlightEventQueues.QUEUE)
    @Transactional
    public void onFlightCreated(Message message) throws IOException {
        FlightCreated event = json.readerFor(FlightCreated.class)
                .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .readValue(message.getBody());
        validate(event);

        int inserted = jdbc.update("""
                INSERT INTO recommendation_events.flight_event_inbox (event_id)
                VALUES (?) ON CONFLICT (event_id) DO NOTHING
                """, event.eventId());
        if (inserted == 0) {
            return;
        }
        var data = event.data();
        jdbc.update("""
                INSERT INTO recommendation_events.flight_creation_audit
                    (event_id, flight_id, flight_number, departure_airport, arrival_airport, occurred_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, event.eventId(), data.flightId(), data.flightNumber(), data.departureAirport(),
                data.arrivalAirport(), OffsetDateTime.ofInstant(event.occurredAt(), ZoneOffset.UTC));
    }

    private static void validate(FlightCreated event) {
        if (event == null || event.eventId() == null || event.occurredAt() == null
                || !FlightCreated.TYPE.equals(event.eventType()) || event.eventVersion() != FlightCreated.VERSION) {
            throw new IllegalArgumentException("Invalid flight creation event envelope");
        }
        var data = event.data();
        if (data == null || data.flightId() <= 0 || data.flightNumber() == null || data.flightNumber().isBlank()
                || data.flightNumber().length() > 255 || !validAirport(data.departureAirport())
                || !validAirport(data.arrivalAirport())) {
            throw new IllegalArgumentException("Invalid flight creation event data");
        }
    }

    private static boolean validAirport(String code) {
        return code != null && code.matches("[A-Z]{3}");
    }
}
