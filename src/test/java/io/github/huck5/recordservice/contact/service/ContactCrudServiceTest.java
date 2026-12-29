package io.github.huck5.recordservice.contact.service;

import io.github.huck5.recordservice.contact.dto.ContactCreateRequest;
import io.github.huck5.recordservice.contact.entity.Contact;
import io.github.huck5.recordservice.contact.event.ContactEventRecorder;
import io.github.huck5.recordservice.contact.event.ContactEventType;
import io.github.huck5.recordservice.contact.exception.ContactNotFoundException;
import io.github.huck5.recordservice.contact.exception.ContactNotValidException;
import io.github.huck5.recordservice.contact.exception.ContactVersionConflictException;
import io.github.huck5.recordservice.contact.repository.ContactRepository;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ContactCrudServiceTest {
    private static final Long EXISTING_CONTACT_VERSION = 1L;

    @Mock
    private ContactRepository repository;
    @Mock
    private ContactEventRecorder eventRecorder;
    private ValidatorFactory validatorFactory;
    private ContactCrudService service;

    @BeforeEach
    void setUp() {
        validatorFactory = Validation.buildDefaultValidatorFactory();
        service = new ContactCrudService(repository, validatorFactory.getValidator(), eventRecorder);
    }

    @AfterEach
    void tearDown() {
        validatorFactory.close();
    }

    @Test
    void insertContactMapsRequestAndReturnsSavedContact() {
        ContactCreateRequest request =
                new ContactCreateRequest("Bob", "Dole", "test@test.com");
        Contact savedContact = mock(Contact.class);
        when(repository.saveAndFlush(any(Contact.class))).thenReturn(savedContact);

        Contact result = service.insertContact(request);

        ArgumentCaptor<Contact> captor = ArgumentCaptor.forClass(Contact.class);
        verify(repository).saveAndFlush(captor.capture());

        Contact submitted = captor.getValue();
        assertEquals("Bob", submitted.getFirstName());
        assertEquals("Dole", submitted.getLastName());
        assertEquals("test@test.com", submitted.getEmail());
        assertSame(savedContact, result);
        verify(eventRecorder).record(ContactEventType.CONTACT_CREATED, savedContact);
    }

    @Test
    void insertImportedContactSavesContactWithoutRecordingAnEvent() {
        ContactCreateRequest request =
                new ContactCreateRequest("Bob", "Dole", "test@test.com");
        Contact savedContact = mock(Contact.class);
        when(repository.saveAndFlush(any(Contact.class))).thenReturn(savedContact);

        Contact result = service.insertImportedContact(request);

        assertSame(savedContact, result);
        verifyNoInteractions(eventRecorder);
    }

    @Test
    void updateContactWhenContactExistsUpdatesFieldsAndReturnsSavedContact() {
        long id = 42L;
        Contact existing = new Contact("Bob", "Dole", "old@example.com", EXISTING_CONTACT_VERSION);
        ContactCreateRequest request =
                new ContactCreateRequest("Robert", "Smith", "new@example.com");

        Contact savedContact = mock(Contact.class);
        when(savedContact.getVersion()).thenReturn(EXISTING_CONTACT_VERSION + 1);
        when(repository.findById(id)).thenReturn(Optional.of(existing));
        when(repository.saveAndFlush(existing)).thenReturn(savedContact);

        Contact result = service.updateContact(id, request, EXISTING_CONTACT_VERSION);

        assertEquals("Robert", existing.getFirstName());
        assertEquals("Smith", existing.getLastName());
        assertEquals("new@example.com", existing.getEmail());
        assertSame(savedContact, result);
        verify(eventRecorder).record(ContactEventType.CONTACT_UPDATED, savedContact);
    }

    @Test
    void updateContactWhenVersionDoesNotChangeRecordsNoEvent() {
        long id = 42L;
        Contact existing = new Contact("Bob", "Dole", "bob@example.com", EXISTING_CONTACT_VERSION);
        ContactCreateRequest sameValues =
                new ContactCreateRequest("Bob", "Dole", "bob@example.com");

        when(repository.findById(id)).thenReturn(Optional.of(existing));
        // Hibernate leaves the version alone when nothing changed.
        when(repository.saveAndFlush(existing)).thenReturn(existing);

        service.updateContact(id, sameValues, EXISTING_CONTACT_VERSION);

        verifyNoInteractions(eventRecorder);
    }

    @Test
    void updateContactWhenContactIsMissingThrowsAndDoesNotSave() {
        long id = 42L;
        ContactCreateRequest request =
                new ContactCreateRequest("Robert", "Smith", "new@example.com");
        when(repository.findById(id)).thenReturn(Optional.empty());

        assertThrows(ContactNotFoundException.class,
                () -> service.updateContact(id, request, EXISTING_CONTACT_VERSION));

        verify(repository, never()).saveAndFlush(any(Contact.class));
        verifyNoInteractions(eventRecorder);
    }

    @Test
    void updateContactWhenExpectedVersionDoesNotMatchThrowsAndDoesNotSave() {
        long id = 42L;
        long incorrectContactVersion = EXISTING_CONTACT_VERSION + 1;
        Contact existing = new Contact("Bob", "Dole", "old@example.com", EXISTING_CONTACT_VERSION);
        ContactCreateRequest request =
                new ContactCreateRequest("Robert", "Smith", "new@example.com");

        when(repository.findById(id)).thenReturn(Optional.of(existing));

        assertThrows(ContactVersionConflictException.class,
                () -> service.updateContact(id, request, incorrectContactVersion));

        assertEquals("Bob", existing.getFirstName());
        assertEquals("Dole", existing.getLastName());
        assertEquals("old@example.com", existing.getEmail());
        verify(repository, never()).saveAndFlush(any());
        verifyNoInteractions(eventRecorder);
    }

    @Test
    void getContactWhenRepositoryFindsNothingThrowsContactNotFound() {
        long id = 99L;
        when(repository.findById(id)).thenReturn(Optional.empty());

        assertThrows(ContactNotFoundException.class, () -> service.getContact(id));
    }

    @ParameterizedTest
    @MethodSource("requestsWithInvalidFields")
    void insertContactWhenAnnotatedConstraintFailsThrowsWithoutSaving(
            ContactCreateRequest request) {

        assertThrows(
                ContactNotValidException.class,
                () -> service.insertContact(request));

        verifyNoInteractions(repository);
    }

    @ParameterizedTest
    @MethodSource("requestsWithInvalidFields")
    void updateContactWhenAnnotatedConstraintFailsThrowsWithoutAccessingRepository(
            ContactCreateRequest request) {

        assertThrows(
                ContactNotValidException.class,
                () -> service.updateContact(42L, request, EXISTING_CONTACT_VERSION));

        verifyNoInteractions(repository);
    }

    @Test
    void insertContactWhenNamesAreAtMaximumLengthSavesContact() {
        String firstName = "a".repeat(50);
        String lastName = "b".repeat(80);

        ContactCreateRequest request =
                new ContactCreateRequest(firstName, lastName, "bob@example.com");

        Contact savedContact =
                new Contact(firstName, lastName, "bob@example.com");

        when(repository.saveAndFlush(any(Contact.class))).thenReturn(savedContact);

        Contact result = service.insertContact(request);

        assertSame(savedContact, result);
        verify(repository).saveAndFlush(any(Contact.class));
    }

    private static Stream<ContactCreateRequest> requestsWithInvalidFields() {
        return Stream.of(
                new ContactCreateRequest(
                        "a".repeat(51), "Dole", "bob@example.com"),
                new ContactCreateRequest(
                        "Bob", "a".repeat(81), "bob@example.com"),
                new ContactCreateRequest(
                        "Bob", "Dole", "not-an-email")
        );
    }
}