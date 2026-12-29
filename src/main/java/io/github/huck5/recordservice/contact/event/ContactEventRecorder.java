package io.github.huck5.recordservice.contact.event;

import io.github.huck5.recordservice.contact.entity.Contact;
import io.github.huck5.recordservice.contact.repository.CrmContactLinkRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Saves a contact event in the outbox table. Nothing is sent to Kafka here.
 */
@Service
public class ContactEventRecorder {
    private final OutboxEventRepository outboxEventRepository;
    private final CrmContactLinkRepository crmContactLinkRepository;
    private final JsonMapper jsonMapper;

    public ContactEventRecorder(OutboxEventRepository outboxEventRepository,
                                CrmContactLinkRepository crmContactLinkRepository,
                                JsonMapper jsonMapper) {
        this.outboxEventRepository = outboxEventRepository;
        this.crmContactLinkRepository = crmContactLinkRepository;
        this.jsonMapper = jsonMapper;
    }

    /**
     * MANDATORY: the event must be saved in the caller's transaction, together with the contact
     * change. Calling this outside a transaction fails instead of saving the event on its own.
     * The contact must already be flushed, so its id and version are the saved ones.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(ContactEventType type, Contact contact) {
        Instant now = Instant.now();
        ContactEvent event = new ContactEvent(
                UUID.randomUUID().toString(),
                ContactEvent.SCHEMA_VERSION,
                type,
                now,
                new ContactEvent.ContactData(contact.getId(), contact.getVersion(),
                        contact.getFirstName(), contact.getLastName(), contact.getEmail()),
                crmLinks(contact));

        outboxEventRepository.save(new OutboxEvent(event.eventId(), contact.getId(), type,
                jsonMapper.writeValueAsString(event), now));
    }

    private List<ContactEvent.CrmLink> crmLinks(Contact contact) {
        return crmContactLinkRepository.findByContact(contact).stream()
                .map(link -> new ContactEvent.CrmLink(
                        link.getConnection().getCrmSource(),
                        link.getConnection().getCrmAccountId(),
                        link.getExternalId()))
                .toList();
    }
}
