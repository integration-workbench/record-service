package io.github.huck5.recordservice.contact.event;

import io.github.huck5.recordservice.CrmSource;

import java.time.Instant;
import java.util.List;

/**
 * The message sent to Kafka when a contact changes. It carries the whole contact, not only what
 * changed, so a reader that skipped an older event still ends up with the right data.
 */
public record ContactEvent(
        String eventId,
        int schemaVersion,
        ContactEventType type,
        Instant occurredAt,
        ContactData contact,
        List<CrmLink> crmLinks) {

    public static final int SCHEMA_VERSION = 1;

    public record ContactData(Long id, Long version, String firstName, String lastName, String email) {
    }

    public record CrmLink(CrmSource source, String accountId, String externalId) {
    }
}
