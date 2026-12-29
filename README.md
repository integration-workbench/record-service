# Record Service

Record Service is the Spring Boot API for storing and managing local contacts in [Integration Workbench](https://github.com/integration-workbench).

It provides versioned contact CRUD, local pagination, and explicit imports from Salesforce and HubSpot. The separate [CRM Integration Service](https://github.com/integration-workbench/crm-integration-service) handles provider authentication and CRM requests.

Imports currently create previously unlinked contacts. Creating or editing a contact through the API also saves a contact event in the `outbox_events` table, in the same transaction (imports and saves that change nothing create no event). Sending these events to Kafka, ongoing synchronization and outbound CRM updates are planned.

## Local setup

Install JDK 21 and start Docker Desktop, or run Docker Engine with the Compose plugin. The Maven Wrapper is included.

From the repository root, start MySQL:

```bash
docker compose up -d mysql
docker compose logs --tail 30 mysql
```

Wait for `ready for connections` on port 3306.

Compose publishes MySQL at `127.0.0.1:3306` and stores its data in the `mysql-data` volume. The credentials below are local development defaults from [compose.yaml](compose.yaml).

### Linux/macOS

```bash
export DB_URL='jdbc:mysql://127.0.0.1:3306/record_service'
export DB_USERNAME='record_app'
export DB_PASSWORD='local-record-password'

./mvnw spring-boot:run
```

### Windows PowerShell

```powershell
$env:DB_URL = 'jdbc:mysql://127.0.0.1:3306/record_service'
$env:DB_USERNAME = 'record_app'
$env:DB_PASSWORD = 'local-record-password'

.\mvnw.cmd spring-boot:run
```

To run from IntelliJ, set the same three variables in the `RecordServiceApplication` run configuration.

Flyway applies database migrations on startup, including the Spring Batch metadata tables in the same MySQL database. Imports start on request. The API is available at `http://localhost:8081`.

Stop the application with Ctrl+C or IntelliJ's Stop button. Stop MySQL while retaining its data with:

```bash
docker compose stop mysql
```

Ordinary local CRUD does not require CRM Integration Service to be running. CRM imports do.

## Contact API

| Method | Path | Purpose |
| --- | --- | --- |
| POST | `/contacts` | Create a contact |
| GET | `/contacts?page=0&size=25&sort=id,asc` | List local contacts |
| GET | `/contacts/{id}` | Read one contact |
| PUT | `/contacts/{id}?expectedVersion={version}` | Replace editable contact fields |
| DELETE | `/contacts/{id}?expectedVersion={version}` | Delete a local contact |
| POST | `/contacts/imports?source={source}` | Start a CRM import and return totals across all pages |
| POST | `/contacts/imports/executions/{executionId}/restart` | Resume a failed CRM import execution |

The following examples use Bash syntax. On Windows, they can be run in Git Bash.

### Create a contact

```bash
curl -i -X POST 'http://localhost:8081/contacts' \
  -H 'Content-Type: application/json' \
  -d '{"firstName":"Ada","lastName":"Lovelace","email":"ada@example.com"}'
```

The response includes the new contact's `id` and `version`.

Validation requires at least one of first name, last name, or email to contain text. First name supports up to 50 characters, last name up to 80, and email must satisfy the configured email-format constraint when supplied.

### List local contacts

```bash
curl -i 'http://localhost:8081/contacts?page=0&size=25&sort=id,asc'
```

The response contains:

| Field | Meaning |
| --- | --- |
| `contacts` | Contacts on the requested page |
| `length` | Total number of local contacts |
| `pageIndex` | Zero-based page index |
| `pageSize` | Requested page size |

Without pagination parameters, the API returns the first page of 25 contacts, sorted by ID.

Local database pagination is separate from CRM retrieval pagination.

### Read one contact

```bash
curl -i 'http://localhost:8081/contacts/1'
```

### Update a contact

Replace the ID and expected version with the contact's current values:

```bash
curl -i -X PUT 'http://localhost:8081/contacts/1?expectedVersion=0' \
  -H 'Content-Type: application/json' \
  -d '{"firstName":"Ada","lastName":"Lovelace","email":"ada.lovelace@example.com"}'
```

The response includes the updated contact and its new version.

An outdated expected version produces `409 Conflict`. Read the contact again to obtain its current version before updating or deleting it.

### Delete a local contact

```bash
curl -i -X DELETE \
  'http://localhost:8081/contacts/1?expectedVersion=1'
```

A successful deletion returns `204 No Content`. This does not delete the contact from Salesforce or HubSpot.

CRM-linked contacts have foreign-key references from their identity links. There is currently no automatic unlinking or cascade deletion for those contacts.

## Import contacts

### Prerequisites

1. Start Record Service and its MySQL database.
2. Configure and start [CRM Integration Service](https://github.com/integration-workbench/crm-integration-service) on `http://localhost:8080`.
3. Ensure the local `crm_connections` entries describe the accounts configured in CRM Integration Service.

The bundled seed migration contains demonstration account entries. Before importing from your own accounts, adjust the local connection data to use the corresponding Salesforce organization ID or HubSpot account ID.

The initial implementation supports one configured account per provider. Connection entries identify those accounts; they do not store credentials or dynamically select different CRM credentials.

### Request an import

Salesforce:

```bash
curl -i -X POST \
  'http://localhost:8081/contacts/imports?source=SALESFORCE'
```

HubSpot:

```bash
curl -i -X POST \
  'http://localhost:8081/contacts/imports?source=HUBSPOT'
```

Use the uppercase source names shown above. No JSON request body is required.

A missing or unsupported source produces `400 Bad Request`.

The request runs synchronously. Record Service follows provider continuation information until it reaches the last page. It can fetch one page ahead while processing the current page, and writes contacts in page order. The `ContactImportResponse` contains totals for the completed import.

### Import response

Example response for a completed Salesforce repeat import.

```json
{
  "source": "SALESFORCE",
  "fetched": 251,
  "imported": 0,
  "skipped": 251,
  "invalidExternalId": 0,
  "invalidContact": 0,
  "failed": 0
}
```

| Field | Meaning |
| --- | --- |
| `source` | Requested CRM provider |
| `fetched` | Number of records returned across the processed pages, including repeated records |
| `imported` | Distinct contacts created by this logical import, including contacts committed before a restart |
| `skipped` | Records already linked before this import or duplicates already counted by this import |
| `invalidExternalId` | Records with a null, empty, or whitespace-only external ID |
| `invalidContact` | Records rejected by local contact validation |
| `failed` | Contact/link writes rejected by a database integrity constraint |

For a completed response, each fetched contact has one outcome:

```text
fetched = imported + skipped + invalidExternalId + invalidContact + failed
```

Imported contacts are available through the ordinary local Contact API.

### Identity and repeat imports

Record Service identifies CRM contacts using the selected connection and the external contact ID.

- A new source identity creates a local contact and its link in one transaction.
- An identity linked before the import is skipped. Replaying a page also preserves local edits on contacts already created by the same import.
- Names and email addresses are not used to infer identity or merge contacts.
- Contacts from different CRM connections remain separate unless explicitly linked through future functionality.
- Importing does not write changes to either CRM.

Repeating an unchanged successful import should report zero new imports and count existing identities as skipped.

### Empty results

If the provider returns no records for the entire import, the summary contains all zero counts. An empty terminal page after earlier pages completes the import with the accumulated totals.

### Failure behaviour

Contact validation failures and database integrity failures are counted individually, and processing continues with subsequent contacts.

The contact and its CRM identity link are saved atomically. If link persistence fails, the new contact is rolled back rather than left without its link.

Other failures, such as an unsuccessful retrieval request, malformed JSON, or an unexpected database/resource failure, abort the operation.

Each contact has its own transaction. Contacts committed before an abort remain saved, and an aborted request does not return the normal completed summary.

### Restart a failed execution

Spring Batch checkpoints page progress, outcome counts, and credited link IDs after each successfully processed page. Contacts committed before a failure remain saved. On restart, Record Service fetches the unfinished page again. It preserves already-linked local values and counts each contact created by that import once.

If you already have the failed execution's numeric ID, use the restart endpoint. Replace `42` with that ID.

```bash
curl -i -X POST 'http://localhost:8081/contacts/imports/executions/42/restart'
```

The restart uses the same logical import and CRM connection. Sending a new request to `POST /contacts/imports?source=…` starts a separate import from the first page. Import history and status lookup, recovery after a process crash or expired cursor, and supported import limits are tracked in [KAN-57](https://fcharleslundaahl.atlassian.net/browse/KAN-57).

## Tests and build

Run the full suite:

### Linux/macOS

```bash
./mvnw test
```

### Windows PowerShell

```powershell
.\mvnw.cmd test
```

Service unit tests use controlled dependencies without live CRM credentials or running CRM services. Database integration tests use Testcontainers to start their own MySQL instance, so Docker must be running for the full suite.

Relevant test areas include:

- Contact CRUD, validation, and optimistic locking.
- Import counts and existing-identity handling.
- Provider pagination, bounded prefetch, and empty terminal pages.
- MySQL-backed checkpoint recovery after later-page retrieval failure and mid-page interruption.
- HTTP serialization of import summaries.
- Missing and unsupported import sources.
- Transaction rollback when identity-link persistence fails.

See the [test README](src/test/README.md) for the import test breakdown.

Build the application and run its tests:

```bash
./mvnw clean package
```

Or in PowerShell:

```powershell
.\mvnw.cmd clean package
```

The packaged application is written under `target/`.
