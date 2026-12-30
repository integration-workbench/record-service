package io.github.huck5.recordservice.contact.event;

import io.github.huck5.recordservice.contact.dto.ContactCreateRequest;
import io.github.huck5.recordservice.contact.entity.Contact;
import io.github.huck5.recordservice.contact.repository.ContactRepository;
import io.github.huck5.recordservice.contact.repository.CrmContactLinkRepository;
import io.github.huck5.recordservice.contact.service.ContactCrudService;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.Sort;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Normal sending, with a real MySQL and a real, healthy Kafka. These tests cannot show that the
 * publisher waits for Kafka to confirm a send: that needs a send that is slow or fails.
 */
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        // No timer: each test decides when a run happens.
        "outbox.publisher.enabled=false",
        "outbox.publisher.batch-size=2"
})
class OutboxPublisherIntegrationTest {
    private static final String TOPIC = "contact-events";
    private static final int PARTITIONS = 3;

    @Container
    @ServiceConnection
    static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");

    // Automatic topic creation is off, as in our local Kafka, so a wrong topic name fails.
    @Container
    @ServiceConnection
    static final KafkaContainer kafka = new KafkaContainer("apache/kafka:4.1.0")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");

    @Autowired
    private OutboxPublisher publisher;
    @Autowired
    private ContactCrudService crudService;
    @Autowired
    private OutboxEventRepository outbox;
    @Autowired
    private ContactRepository contacts;
    @Autowired
    private CrmContactLinkRepository links;
    @Autowired
    private JsonMapper jsonMapper;

    private KafkaConsumer<String, String> consumer;

    @BeforeAll
    static void createTopic() throws Exception {
        try (Admin admin = Admin.create(
                Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(TOPIC, PARTITIONS, (short) 1))).all().get();
        }
    }

    @BeforeEach
    void clearTablesAndSkipOldMessages() {
        outbox.deleteAllInBatch();
        links.deleteAllInBatch();
        contacts.deleteAllInBatch();

        // The topic keeps messages from earlier tests, so start reading at its current end.
        consumer = new KafkaConsumer<>(
                Map.of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()),
                new StringDeserializer(), new StringDeserializer());
        List<TopicPartition> partitions = IntStream.range(0, PARTITIONS)
                .mapToObj(partition -> new TopicPartition(TOPIC, partition))
                .toList();
        consumer.assign(partitions);
        consumer.seekToEnd(partitions);
        // seekToEnd only takes effect when the position is used, so ask for it now.
        partitions.forEach(consumer::position);
    }

    @AfterEach
    void closeConsumer() {
        consumer.close();
    }

    @Test
    void pendingEventsAreSentWithTheirContactIdAsKey() {
        insertContact("Ada");
        insertContact("Grace");

        publisher.publishPendingEvents();

        Map<String, String> payloadsByKey = receive(2).stream()
                .collect(Collectors.toMap(ConsumerRecord::key, ConsumerRecord::value));
        List<OutboxEvent> rows = outboxRows();
        assertEquals(2, rows.size());
        for (OutboxEvent row : rows) {
            String sent = payloadsByKey.get(row.getContactId().toString());
            assertNotNull(sent, "no message with key " + row.getContactId());
            // Compared as JSON, because spacing and field order carry no meaning.
            assertEquals(jsonMapper.readTree(row.getPayload()), jsonMapper.readTree(sent));
        }
    }

    @Test
    void sentEventIsMarkedPublishedWithATime() {
        insertContact("Ada");

        publisher.publishPendingEvents();

        OutboxEvent row = outboxRows().getFirst();
        assertEquals(OutboxStatus.PUBLISHED, row.getStatus());
        assertNotNull(row.getPublishedAt());
    }

    @Test
    void eventsForOneContactArriveInOrderInOnePartition() {
        Contact contact = insertContact("Ada");
        contact = renameContact(contact, "Augusta");
        renameContact(contact, "Augusta Ada");

        // Three events with a limit of 2 take two runs, so this checks the order across runs too.
        publisher.publishPendingEvents();
        publisher.publishPendingEvents();

        List<ConsumerRecord<String, String>> messages = receive(3);
        assertEquals(1, messages.stream().map(ConsumerRecord::partition).distinct().count(),
                "events for one contact must share a partition");
        assertEquals(List.of(0L, 1L, 2L), messages.stream().map(this::contactVersion).toList());
    }

    @Test
    void publishedEventIsNotSentAgain() {
        insertContact("Ada");

        publisher.publishPendingEvents();
        publisher.publishPendingEvents();

        assertEquals(1, receive(1).size());
    }

    @Test
    void eachRunSendsAtMostTheBatchSizeOldestFirst() {
        String first = insertContact("Ada").getId().toString();
        String second = insertContact("Grace").getId().toString();
        String third = insertContact("Katherine").getId().toString();

        publisher.publishPendingEvents();

        // Compared as sets, because Kafka keeps no order between different contacts.
        assertEquals(Set.of(first, second), keys(receive(2)));
        assertEquals(List.of(OutboxStatus.PUBLISHED, OutboxStatus.PUBLISHED, OutboxStatus.PENDING),
                outboxRows().stream().map(OutboxEvent::getStatus).toList());

        publisher.publishPendingEvents();

        assertEquals(Set.of(third), keys(receive(1)));
        assertEquals(OutboxStatus.PUBLISHED, outboxRows().getLast().getStatus());
    }

    private Contact insertContact(String firstName) {
        return crudService.insertContact(new ContactCreateRequest(firstName, null, "test@example.com"));
    }

    private Contact renameContact(Contact contact, String firstName) {
        return crudService.updateContact(contact.getId(),
                new ContactCreateRequest(firstName, null, "test@example.com"), contact.getVersion());
    }

    private List<OutboxEvent> outboxRows() {
        return outbox.findAll(Sort.by("id"));
    }

    private long contactVersion(ConsumerRecord<String, String> message) {
        return jsonMapper.readValue(message.value(), ContactEvent.class).contact().version();
    }

    private static Set<String> keys(List<ConsumerRecord<String, String>> messages) {
        return messages.stream().map(ConsumerRecord::key).collect(Collectors.toSet());
    }

    /**
     * Reads the messages that arrived since the last call. Waits up to 10 seconds for the expected
     * number, then a moment longer so that extra messages, such as repeats, are noticed too.
     */
    private List<ConsumerRecord<String, String>> receive(int expected) {
        List<ConsumerRecord<String, String>> messages = new ArrayList<>();
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (messages.size() < expected && System.nanoTime() < deadline) {
            consumer.poll(Duration.ofMillis(200)).forEach(messages::add);
        }
        consumer.poll(Duration.ofSeconds(1)).forEach(messages::add);

        assertEquals(expected, messages.size(), "number of messages received");
        return messages;
    }
}
