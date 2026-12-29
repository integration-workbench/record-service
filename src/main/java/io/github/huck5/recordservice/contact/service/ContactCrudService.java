package io.github.huck5.recordservice.contact.service;

import io.github.huck5.recordservice.contact.dto.ContactCreateRequest;
import io.github.huck5.recordservice.contact.entity.Contact;
import io.github.huck5.recordservice.contact.event.ContactEventRecorder;
import io.github.huck5.recordservice.contact.event.ContactEventType;
import io.github.huck5.recordservice.contact.exception.*;
import io.github.huck5.recordservice.contact.repository.ContactRepository;
import jakarta.transaction.Transactional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import jakarta.validation.Validator;

import java.util.Objects;

@Service
public class ContactCrudService {
    private final ContactRepository contactRepository;
    private final Validator validator;
    private final ContactEventRecorder contactEventRecorder;

    public ContactCrudService(ContactRepository contactRepository, Validator validator,
                              ContactEventRecorder contactEventRecorder) {
        this.contactRepository = contactRepository;
        this.validator = validator;
        this.contactEventRecorder = contactEventRecorder;
    }

    public Contact getContact(Long id) {
        return contactRepository.findById(id).orElseThrow(
                () -> new ContactNotFoundException("Contact: " + id + " not found"));
    }

    public Page<Contact> getContacts(Pageable pageable) {
        return contactRepository.findAll(pageable);
    }

    @Transactional
    public Contact insertContact(ContactCreateRequest contactRequest) {
        Contact saved = saveNewContact(contactRequest);
        contactEventRecorder.record(ContactEventType.CONTACT_CREATED, saved);
        return saved;
    }

    /**
     * Saves a contact that came from a CRM import. It creates no event: the contact came from
     * the CRM, so there is nothing to send back to it.
     */
    @Transactional
    public Contact insertImportedContact(ContactCreateRequest contactRequest) {
        return saveNewContact(contactRequest);
    }

    @Transactional
    public Contact updateContact(Long id, ContactCreateRequest contactRequest, Long expectedVersion) {
        validateContact(contactRequest);

        Contact contact = getContact(id);

        if (!Objects.equals(expectedVersion, contact.getVersion())) {
            throw new ContactVersionConflictException(
                    "Cannot update contact [%d]: expected version [%d], found [%d]"
                            .formatted(id, expectedVersion, contact.getVersion()));
        }

        Long versionBefore = contact.getVersion();
        contact.setFirstName(contactRequest.getFirstName());
        contact.setLastName(contactRequest.getLastName());
        contact.setEmail(contactRequest.getEmail());

        // Flush so the version in the event is the new one. Hibernate skips the UPDATE when no
        // field changed, so the version stays the same and no event is needed.
        Contact saved = contactRepository.saveAndFlush(contact);
        if (!Objects.equals(versionBefore, saved.getVersion())) {
            contactEventRecorder.record(ContactEventType.CONTACT_UPDATED, saved);
        }
        return saved;
    }

    @Transactional
    public void deleteContact(Long id, Long expectedVersion) {
        Contact contact = getContact(id);

        if (!Objects.equals(expectedVersion, contact.getVersion())) {
            throw new ContactVersionConflictException(
                    "Cannot delete contact [%d]: expected version [%d], found [%d]"
                            .formatted(id, expectedVersion, contact.getVersion()));
        }

        contactRepository.delete(contact);
    }

    private Contact saveNewContact(ContactCreateRequest contactRequest) {
        validateContact(contactRequest);

        Contact contact = new Contact(contactRequest.getFirstName(), contactRequest.getLastName(),
                contactRequest.getEmail());
        // Flush so the id and version are set before an event is built from them.
        return contactRepository.saveAndFlush(contact);
    }

    private void validateContact(ContactCreateRequest request) {
        if (isContactEmpty(request)) {
            throw new ContactNotValidException(
                    "Provide a first name, last name, or email.");
        }

        if (!validator.validate(request).isEmpty()) {
            throw new ContactNotValidException(
                    "Contact fields do not meet the validation requirements.");
        }
    }

    private boolean isContactEmpty(ContactCreateRequest contactRequest) {
        return !StringUtils.hasText(contactRequest.getFirstName()) && !StringUtils.hasText(
                contactRequest.getLastName()) && !StringUtils.hasText(contactRequest.getEmail());
    }
}
