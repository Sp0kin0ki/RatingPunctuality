package edu.rutmiit.enterprise.recommendation.config;

import edu.rutmiit.enterprise.events.FlightCreated;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class FlightEventQueues {

    public static final String QUEUE = "recommendation.flight.created.v1";
    private static final String DLX = "flights.dead-letter.v1";
    private static final String DLQ = "recommendation.flight.created.dlq.v1";

    @Bean
    Declarables flightCreatedTopology() {
        var exchange = new TopicExchange(FlightCreated.EXCHANGE);
        var deadLetters = new DirectExchange(DLX);
        var queue = QueueBuilder.durable(QUEUE).deadLetterExchange(DLX).deadLetterRoutingKey(DLQ).build();
        var deadLetterQueue = QueueBuilder.durable(DLQ).build();
        return new Declarables(exchange, deadLetters, queue, deadLetterQueue,
                BindingBuilder.bind(queue).to(exchange).with(FlightCreated.ROUTING_KEY),
                BindingBuilder.bind(deadLetterQueue).to(deadLetters).with(DLQ));
    }
}
