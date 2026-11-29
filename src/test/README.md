# Test scope

The import tests follow the current component boundaries:

| Test | Responsibility |
| --- | --- |
| `ContactImportClientTest` | One HTTP request, source routing, cursor encoding, envelope parsing, and preserved network failures. |
| `ContactImportTaskletTest` | Page traversal, outcome totals, sequential writes, one-page prefetch, and propagated fatal failures. |
| `ContactImportJobServiceTest` | Job parameters, completed summary, and incomplete executions with preserved causes. |
| `ContactControllerTest` | HTTP binding, summary JSON, and nested import failures mapped to Problem Details. |
| `ContactImportPersistenceServiceIntegrationTest` | Real MySQL contact/link atomicity, per-contact commits, invalid records, and duplicate handling that preserves local edits. |
| `ContactImportJobIntegrationTest` | MySQL-backed Batch metadata, multipage totals, and checkpoint recovery with preserved local edits. |
| `CrmContactLinkRepositoryTest` | Connection-scoped lookup and database uniqueness constraints. |

Existing CRUD validation, optimistic locking, and overlapping update tests remain.
No separate tests are needed for DTO builders, the enum, exception constructors, or executor getters.
The real job tests exercise `BatchConfig`; they do not replace the tasklet with a test implementation.

## Run

Java 21; Docker is required for the MySQL integration and repository tests.

```bash
# Fast component and MVC tests; no Docker or running CRM services required.
./mvnw -Dtest=ContactImportClientTest,ContactImportTaskletTest,ContactImportJobServiceTest,ContactControllerTest,ContactCrudServiceTest test

# Complete suite, including disposable MySQL containers.
./mvnw test
```

The prefetch test uses explicit latches with bounded waits, not sleeps. It blocks each
current page's persistence, observes the next page's retrieval, and verifies that
neither the following fetch nor the next page's persistence has started prematurely.

## Checkpoint and restart coverage

`ContactImportJobIntegrationTest` runs the real Spring Batch job against MySQL with controlled CRM pages. Its acceptance cases cover:

- A contact repeated on a later page, counted once as imported and once as skipped, followed by an empty terminal page.
- A later-page fetch failure and restart of the same logical import, with cumulative totals and local edits preserved.
- A failure midway through a page after one contact commits, followed by replay that imports each distinct contact once and preserves local edits.

The test starts another execution with the same job parameters to exercise Batch checkpoint replay.
