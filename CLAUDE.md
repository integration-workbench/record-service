# Record Service

Spring Boot (Java 21) API that stores contacts locally for Integration Workbench and imports them from Salesforce and HubSpot through [crm-integration-service](../crm-integration-service). Port 8081, MySQL via Docker Compose.

## Layout

- `contact/`: `controller`, `dto`, `entity`, `repository`, `service`, `exception`, `batch` (Spring Batch import job) and `client` (HTTP client for the CRM Integration Service).
- `config/` and `web/filter/`: application configuration and request filters.
- `src/main/resources/db/migration`: Flyway migrations (`V00N__description.sql`). They also create the Spring Batch metadata tables.
- `src/test` mirrors `src/main`; shared test helpers live in `support/`.

## Commands

```sh
docker compose up -d mysql            # wait for "ready for connections"
./mvnw spring-boot:run                # needs DB_URL, DB_USERNAME, DB_PASSWORD (see README)
./mvnw test
```

CI runs `./mvnw --batch-mode --no-transfer-progress test` on JDK 21. Use `.\mvnw.cmd` in Windows PowerShell.

## Conventions

- Updates and deletes require `expectedVersion` (optimistic locking).
- Every schema change is a new Flyway migration. Never edit a migration that has already been applied.
- Database tests use Testcontainers. Run the tests before calling a change done.
- Imports currently create previously unlinked contacts. API creates and edits save a contact event in `outbox_events` in the same transaction; nothing sends these to Kafka yet. Ongoing synchronization and outbound CRM updates are planned.

## Working agreements

- Explain your reasoning and discuss design choices before changing code. Make small changes that are easy to review, and ask before editing files.
- Review honestly: point out bugs, missing tests and risky assumptions.
- Never read, print, edit or commit secrets (`*.env` files, `.secrets/`, signing keys). Keep credentials out of the repository.
- Keep the README accurate when behavior changes, and describe only what is built and tested.
- Branches are named `KAN-<number>-short-description`; commit messages usually start `KAN-<number> - `. Changes reach `master` through pull requests.
