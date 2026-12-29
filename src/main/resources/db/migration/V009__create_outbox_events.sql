-- Contact changes waiting to be sent to Kafka (transactional outbox).
-- A row is written in the same transaction as the contact change, so either both are saved or neither is.
-- contact_id has no foreign key: events must outlive the contact (deletes will create events later).
CREATE TABLE outbox_events
(
    id           BIGINT AUTO_INCREMENT PRIMARY KEY,
    event_id     VARCHAR(36)  NOT NULL,
    contact_id   BIGINT       NOT NULL,
    event_type   VARCHAR(50)  NOT NULL,
    payload      JSON         NOT NULL,
    status       VARCHAR(20)  NOT NULL,
    created_at   TIMESTAMP(6) NOT NULL,
    published_at TIMESTAMP(6) NULL,

    CONSTRAINT uq_outbox_event_id UNIQUE (event_id)
);

-- The publisher reads pending events oldest first.
CREATE INDEX ix_outbox_events_status_id ON outbox_events (status, id);
