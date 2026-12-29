package io.github.huck5.recordservice.contact.event;

import io.github.huck5.recordservice.CrmSource;
import io.github.huck5.recordservice.contact.dto.ContactCreateRequest;
import io.github.huck5.recordservice.contact.entity.Contact;
import io.github.huck5.recordservice.contact.entity.CrmConnection;
import io.github.huck5.recordservice.contact.entity.CrmContactLink;
import io.github.huck5.recordservice.contact.repository.ContactRepository;
import io.github.huck5.recordservice.contact.repository.CrmConnectionRepository;
import io.github.huck5.recordservice.contact.repository.CrmContactLinkRepository;
import io.github.huck5.recordservice.contact.service.ContactCrudService;
import io.github.huck5.recordservice.contact.service.ContactImportPersistenceService;
import io.github.huck5.recordservice.contact.service.ImportOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.github.huck5.recordservice.support.ContactImportFixtures.contact;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ContactEventRecorderIntegrationTest {
    private static final String TEST_IMPORT_ID = "00000000-0000-0000-0000-000000000002";

    @Container
    @ServiceConnection
    static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");

    @Autowired
    private ContactCrudService crudService;
    @Autowired
    private ContactImportPersistenceService importService;
    @Autowired
    private ContactRepository contacts;
    @Autowired
    private CrmContactLinkRepository links;
    @Autowired
    private CrmConnectionRepository connections;
    @Autowired
    private OutboxEventRepository outbox;
    @Autowired
    private JsonMapper jsonMapper;
    @MockitoSpyBean
    private ContactEventRecorder recorder;

    @BeforeEach
    void clearTables() {
        outbox.deleteAllInBatch();
        links.deleteAllInBatch();
        contacts.deleteAllInBatch();
    }

    @Test
    void insertContactSavesPendingCreatedEventWithSavedContact() {
        Contact saved = crudService.insertContact(new ContactCreateRequest("Ada", null, "ada@example.com"));

        OutboxEvent row = onlyOutboxRow();
        assertEquals(ContactEventType.CONTACT_CREATED, row.getEventType());
        assertEquals(OutboxStatus.PENDING, row.getStatus());
        assertEquals(saved.getId(), row.getContactId());
        assertNotNull(row.getCreatedAt());
        assertNull(row.getPublishedAt());

        ContactEvent event = jsonMapper.readValue(row.getPayload(), ContactEvent.class);
        assertEquals(row.getEventId(), event.eventId());
        assertEquals(1, event.schemaVersion());
        assertEquals(ContactEventType.CONTACT_CREATED, event.type());
        assertNotNull(event.occurredAt());
        assertEquals(new ContactEvent.ContactData(saved.getId(), 0L, "Ada", null, "ada@example.com"),
                event.contact());
        assertEquals(List.of(), event.crmLinks());
    }

    @Test
    void payloadUsesTheAgreedFieldNames() {
        crudService.insertContact(new ContactCreateRequest("Ada", null, "ada@example.com"));

        JsonNode json = jsonMapper.readTree(onlyOutboxRow().getPayload());
        for (String field : List.of("eventId", "schemaVersion", "type", "occurredAt", "contact", "crmLinks")) {
            assertTrue(json.has(field), "missing " + field);
        }
        for (String field : List.of("id", "version", "firstName", "lastName", "email")) {
            assertTrue(json.get("contact").has(field), "missing contact." + field);
        }
        // Empty fields are sent as null, not left out.
        assertTrue(json.get("contact").get("lastName").isNull());
        // Times are ISO-8601 text, not a number.
        assertTrue(json.get("occurredAt").toString().startsWith("\""));
    }

    /**
     * Readers depend on these exact strings, so a renamed Java enum constant must fail here. The other
     * tests read the JSON back into ContactEvent, which would pass with any value.
     */
    @Test
    void payloadUsesTheAgreedEnumValues() {
        Contact original = crudService.insertContact(new ContactCreateRequest("Ada", null, "ada@example.com"));
        assertEquals("CONTACT_CREATED", jsonMapper.readTree(onlyOutboxRow().getPayload()).get("type").asString());

        links.saveAndFlush(new CrmContactLink(connections.findByCrmSource(CrmSource.SALESFORCE).orElseThrow(),
                original, "sf-1", TEST_IMPORT_ID));
        links.saveAndFlush(new CrmContactLink(connections.findByCrmSource(CrmSource.HUBSPOT).orElseThrow(),
                original, "hs-1", TEST_IMPORT_ID));
        outbox.deleteAllInBatch();
        crudService.updateContact(original.getId(),
                new ContactCreateRequest("Ada", "Lovelace", "ada@example.com"), original.getVersion());

        JsonNode json = jsonMapper.readTree(onlyOutboxRow().getPayload());
        assertEquals("CONTACT_UPDATED", json.get("type").asString());
        Set<String> sources = new HashSet<>();
        json.get("crmLinks").forEach(link -> sources.add(link.get("source").asString()));
        assertEquals(Set.of("SALESFORCE", "HUBSPOT"), sources);
    }

    @Test
    void updateContactSavesEventWithNewVersionAndCrmLinks() {
        Contact original = crudService.insertContact(new ContactCreateRequest("Ada", null, "ada@example.com"));
        CrmConnection salesforce = connections.findByCrmSource(CrmSource.SALESFORCE).orElseThrow();
        links.saveAndFlush(new CrmContactLink(salesforce, original, "sf-1", TEST_IMPORT_ID));
        outbox.deleteAllInBatch();

        Contact updated = crudService.updateContact(original.getId(),
                new ContactCreateRequest("Ada", "Lovelace", "ada@example.com"), original.getVersion());

        assertEquals(1L, updated.getVersion());
        OutboxEvent row = onlyOutboxRow();
        assertEquals(ContactEventType.CONTACT_UPDATED, row.getEventType());
        ContactEvent event = jsonMapper.readValue(row.getPayload(), ContactEvent.class);
        assertEquals(new ContactEvent.ContactData(original.getId(), 1L, "Ada", "Lovelace", "ada@example.com"),
                event.contact());
        assertEquals(List.of(new ContactEvent.CrmLink(CrmSource.SALESFORCE, salesforce.getCrmAccountId(), "sf-1")),
                event.crmLinks());
    }

    @Test
    void updateContactWithSameValuesSavesNoEventAndKeepsVersion() {
        Contact original = crudService.insertContact(new ContactCreateRequest("Ada", null, "ada@example.com"));
        outbox.deleteAllInBatch();

        Contact result = crudService.updateContact(original.getId(),
                new ContactCreateRequest("Ada", null, "ada@example.com"), original.getVersion());

        assertEquals(original.getVersion(), result.getVersion());
        assertEquals(0, outbox.count());
    }

    @Test
    void importedContactSavesNoEvent() {
        CrmConnection salesforce = connections.findByCrmSource(CrmSource.SALESFORCE).orElseThrow();

        ImportOutcome outcome = importService.importContact(salesforce, contact("sf-2"), new HashSet<>(), TEST_IMPORT_ID);

        assertEquals(ImportOutcome.IMPORTED, outcome);
        assertEquals(1, contacts.count());
        assertEquals(0, outbox.count());
    }

    @Test
    void whenEventCannotBeSavedNewContactIsNotSavedEither() {
        failEventRecording();

        assertThrows(IllegalStateException.class,
                () -> crudService.insertContact(new ContactCreateRequest("Ada", null, "ada@example.com")));

        assertEquals(0, contacts.count());
        assertEquals(0, outbox.count());
    }

    @Test
    void whenEventCannotBeSavedContactEditIsRolledBack() {
        Contact original = crudService.insertContact(new ContactCreateRequest("Ada", null, "ada@example.com"));
        outbox.deleteAllInBatch();
        failEventRecording();

        assertThrows(IllegalStateException.class, () -> crudService.updateContact(original.getId(),
                new ContactCreateRequest("Ada", "Lovelace", "ada@example.com"), original.getVersion()));

        Contact reloaded = contacts.findById(original.getId()).orElseThrow();
        assertNull(reloaded.getLastName());
        assertEquals(original.getVersion(), reloaded.getVersion());
        assertEquals(0, outbox.count());
    }

    @Test
    void recordingOutsideATransactionIsRefused() {
        Contact saved = contacts.saveAndFlush(new Contact("Ada", null, "ada@example.com"));

        assertThrows(IllegalTransactionStateException.class,
                () -> recorder.record(ContactEventType.CONTACT_UPDATED, saved));
        assertEquals(0, outbox.count());
    }

    /**
     * The spy sits behind Spring's transaction proxy. Stub the object inside the proxy, so setting up
     * the stub does not itself go through the MANDATORY transaction check.
     */
    private void failEventRecording() {
        ContactEventRecorder target = AopTestUtils.getUltimateTargetObject(recorder);
        doThrow(new IllegalStateException("outbox unavailable")).when(target).record(any(), any());
    }

    private OutboxEvent onlyOutboxRow() {
        List<OutboxEvent> rows = outbox.findAll();
        assertEquals(1, rows.size());
        return rows.getFirst();
    }
}
