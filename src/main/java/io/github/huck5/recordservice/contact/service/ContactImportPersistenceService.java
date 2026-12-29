package io.github.huck5.recordservice.contact.service;

import io.github.huck5.recordservice.contact.dto.ContactCreateRequest;
import io.github.huck5.recordservice.contact.dto.CrmContactDto;
import io.github.huck5.recordservice.contact.entity.Contact;
import io.github.huck5.recordservice.contact.entity.CrmConnection;
import io.github.huck5.recordservice.contact.entity.CrmContactLink;
import io.github.huck5.recordservice.contact.exception.ContactNotValidException;
import io.github.huck5.recordservice.contact.repository.CrmContactLinkRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.util.Optional;
import java.util.Set;

@Service
public class ContactImportPersistenceService {
    private final CrmContactLinkRepository crmContactLinkRepository;
    private final ContactCrudService contactCrudService;
    private final TransactionTemplate perContactTransaction;

    public ContactImportPersistenceService(CrmContactLinkRepository crmContactLinkRepository,
                                           PlatformTransactionManager transactionManager,
                                           ContactCrudService contactCrudService) {
        this.crmContactLinkRepository = crmContactLinkRepository;
        this.contactCrudService = contactCrudService;

        this.perContactTransaction = new TransactionTemplate(transactionManager);

        this.perContactTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public ImportOutcome importContact(CrmConnection connection, CrmContactDto incoming, Set<Long> creditedIds, String importId) {
        String externalId = incoming.getExternalId();
        if (!StringUtils.hasText(externalId)) {
            return ImportOutcome.INVALID_EXTERNAL_ID;
        }

        try {
            Long linkId = perContactTransaction.execute(status -> {
                Optional<CrmContactLink> optionalLink = crmContactLinkRepository.findByConnectionAndExternalId(connection,
                        externalId);

                if (optionalLink.isPresent()) {
                    CrmContactLink link = optionalLink.get();
                    return importId.equals(link.getCreatedByImportId()) ? link.getId() : null;
                }

                return saveContactAndLink(connection, incoming, importId);
            });

            return linkId != null && creditedIds.add(linkId) ? ImportOutcome.IMPORTED : ImportOutcome.SKIPPED;
        } catch (ContactNotValidException e) {
            return ImportOutcome.INVALID_CONTACT;
        } catch (DataIntegrityViolationException e) {
            return ImportOutcome.FAILED;
        }
    }

    private Long saveContactAndLink(CrmConnection connection, CrmContactDto incoming, String importId) {
        ContactCreateRequest request = new ContactCreateRequest(
                incoming.getFirstName(),
                incoming.getLastName(),
                incoming.getEmail());

        Contact savedContact = contactCrudService.insertImportedContact(request);

        return crmContactLinkRepository.save(
                new CrmContactLink(connection, savedContact, incoming.getExternalId(), importId)).getId();
    }
}
