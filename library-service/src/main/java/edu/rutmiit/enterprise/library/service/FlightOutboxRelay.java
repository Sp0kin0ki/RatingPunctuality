package edu.rutmiit.enterprise.library.service;

import edu.rutmiit.enterprise.events.FlightCreated;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "flight.events.relay.enabled", matchIfMissing = true)
public class FlightOutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(FlightOutboxRelay.class);

    private final JdbcTemplate jdbc;
    private final RabbitTemplate rabbit;

    @Scheduled(fixedDelay = 1000)
    public void publishPending() {
        var pending = jdbc.query("""
                SELECT event_id, payload FROM flight_catalog.outbox_events
                WHERE published_at IS NULL AND next_attempt_at <= CURRENT_TIMESTAMP AND event_type = ?
                ORDER BY next_attempt_at, occurred_at LIMIT 20
                """, (row, index) -> new OutboxEvent(row.getObject("event_id", UUID.class), row.getString("payload")),
                FlightCreated.TYPE);
        for (OutboxEvent event : pending) {
            // Reserve the next attempt in PostgreSQL before doing any network I/O.
            int claimed = jdbc.update("""
                    UPDATE flight_catalog.outbox_events
                    SET attempt_count = attempt_count + 1,
                        next_attempt_at = CURRENT_TIMESTAMP
                            + LEAST(30, 5 * (1 << LEAST(attempt_count, 3))) * INTERVAL '1 second'
                    WHERE event_id = ? AND published_at IS NULL AND next_attempt_at <= CURRENT_TIMESTAMP
                    """, event.id());
            if (claimed == 0) {
                continue;
            }
            if (!publish(event)) {
                return;
            }
            jdbc.update("""
                    UPDATE flight_catalog.outbox_events SET published_at = CURRENT_TIMESTAMP
                    WHERE event_id = ? AND published_at IS NULL
                    """, event.id());
        }
    }

    private boolean publish(OutboxEvent event) {
        var message = MessageBuilder.withBody(event.payload().getBytes(StandardCharsets.UTF_8))
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setMessageId(event.id().toString())
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .build();
        var correlation = new CorrelationData();
        try {
            rabbit.send(FlightCreated.EXCHANGE, FlightCreated.ROUTING_KEY, message, correlation);
            var confirm = correlation.getFuture().get(2, TimeUnit.SECONDS);
            if (confirm.isAck() && correlation.getReturned() == null) {
                return true;
            }
            log.warn("Broker rejected or returned flight event {}", event.id());
        } catch (AmqpException | ExecutionException | TimeoutException error) {
            log.warn("Could not publish flight event {}: {}", event.id(), error.toString());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    private record OutboxEvent(UUID id, String payload) {}
}
