package io.github.huck5.recordservice.contact.event;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Limit;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Publishes pending outbox_events to Kafka.
 */
@Service
public class OutboxPublisher {
    private final OutboxEventRepository outboxEventRepository;
    private final KafkaTemplate<String, String> template;
    private final int batchSize;

    public static final String TOPIC = "contact-events";

    public OutboxPublisher(OutboxEventRepository outboxEventRepository,
                           KafkaTemplate<String, String> template,
                           @Value("${outbox.publisher.batch-size}") int batchSize) {
        this.outboxEventRepository = outboxEventRepository;
        this.template = template;
        this.batchSize = batchSize;
    }

    public void publishPendingEvents() {
        List<OutboxEvent> events = outboxEventRepository.findByStatusOrderById(OutboxStatus.PENDING,
                Limit.of(batchSize));

        for (OutboxEvent event : events) {
            CompletableFuture<SendResult<String, String>> waitingResult = template.send(TOPIC,
                    String.valueOf(event.getContactId()), event.getPayload());

            try {
                waitingResult.get(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            } catch (ExecutionException e) {
                throw new RuntimeException(e);
            } catch (TimeoutException e) {
                throw new RuntimeException(e);
            }

            event.markPublished();
            outboxEventRepository.save(event);
        }
    }
}
