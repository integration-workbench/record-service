package io.github.huck5.recordservice.contact.repository;

import io.github.huck5.recordservice.contact.entity.Contact;
import io.github.huck5.recordservice.contact.entity.CrmConnection;
import io.github.huck5.recordservice.contact.entity.CrmContactLink;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface CrmContactLinkRepository extends JpaRepository<CrmContactLink, Long> {
    boolean existsByConnectionAndExternalId(CrmConnection connection, String externalId);
    Optional<CrmContactLink> findByConnectionAndExternalId(CrmConnection connection, String externalId);
    List<CrmContactLink> findByContact(Contact contact);
}
