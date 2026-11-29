package io.github.huck5.recordservice.contact.batch;

import io.github.huck5.recordservice.CrmSource;
import io.github.huck5.recordservice.contact.client.ContactImportClient;
import io.github.huck5.recordservice.contact.dto.CrmContactDto;
import io.github.huck5.recordservice.contact.entity.CrmConnection;
import io.github.huck5.recordservice.contact.exception.ImportRequestFailedException;
import io.github.huck5.recordservice.contact.repository.CrmConnectionRepository;
import io.github.huck5.recordservice.contact.service.ContactImportJobService;
import io.github.huck5.recordservice.contact.service.ContactImportPersistenceService;
import io.github.huck5.recordservice.contact.service.ImportOutcome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.scope.context.StepContext;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.batch.test.MetaDataInstanceFactory;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.github.huck5.recordservice.support.ContactImportFixtures.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@Timeout(20)
class ContactImportTaskletTest {
    @Mock private ContactImportClient client;
    @Mock private ContactImportPersistenceService persistence;
    @Mock private CrmConnectionRepository connections;
    private final CrmConnection connection = new CrmConnection(CrmSource.SALESFORCE, "test-account");
    private ExecutorService prefetch;
    private ContactImportTasklet tasklet;
    private StepExecution step;
    private ChunkContext chunkContext;
    private String importId;

    @BeforeEach
    void setUp() {
        // Two available workers ensure a single-thread queue cannot hide unbounded prefetch.
        prefetch = Executors.newFixedThreadPool(2);
        tasklet = new ContactImportTasklet(client, prefetch, persistence, connections);
        step = MetaDataInstanceFactory.createStepExecution(parameters(42L));
        importId = step.getJobParameters().getString(ContactImportJobService.IMPORT_ID);
        chunkContext = new ChunkContext(new StepContext(step));
        when(connections.findById(42L)).thenReturn(Optional.of(connection));
    }

    @AfterEach
    void stopWorkers() throws InterruptedException {
        prefetch.shutdownNow();
        assertTrue(prefetch.awaitTermination(5, SECONDS), "Prefetch workers did not stop");
    }

    @Test
    void processesEveryPageAndTotalsAllContactOutcomes() throws Exception {
        when(client.fetchPage(CrmSource.SALESFORCE, null)).thenReturn(page("page-2", "one", "two"));
        when(client.fetchPage(CrmSource.SALESFORCE, "page-2")).thenReturn(page("page-3", "three", "four"));
        when(client.fetchPage(CrmSource.SALESFORCE, "page-3")).thenReturn(page(null, "five", "six"));
        when(persistence.importContact(same(connection), any(CrmContactDto.class), anySet(), eq(importId)))
                .thenReturn(ImportOutcome.IMPORTED, ImportOutcome.SKIPPED, ImportOutcome.INVALID_EXTERNAL_ID,
                        ImportOutcome.INVALID_CONTACT, ImportOutcome.FAILED, ImportOutcome.IMPORTED);

        assertEquals(RepeatStatus.FINISHED, executeThreePages());

        ExecutionContext context = step.getExecutionContext();
        assertEquals(6L, context.getLong("counts.FETCHED"));
        assertEquals(2L, context.getLong("counts.IMPORTED"));
        for (ImportOutcome outcome : ImportOutcome.values()) {
            if (outcome != ImportOutcome.IMPORTED) {
                assertEquals(1L, context.getLong("counts." + outcome.name()), outcome.name());
            }
        }
        InOrder writes = inOrder(persistence);
        for (String id : new String[]{"one", "two", "three", "four", "five", "six"}) {
            writes.verify(persistence).importContact(same(connection), eq(contact(id)), anySet(), eq(importId));
        }
        verify(client).fetchPage(CrmSource.SALESFORCE, null);
        verify(client).fetchPage(CrmSource.SALESFORCE, "page-2");
        verify(client).fetchPage(CrmSource.SALESFORCE, "page-3");
        verifyNoMoreInteractions(client, persistence);
    }

    @Test
    void emptyTerminalPageFinishesWithZeroCounts() throws Exception {
        when(client.fetchPage(CrmSource.SALESFORCE, null)).thenReturn(page(null));

        assertEquals(RepeatStatus.FINISHED, executePage());

        assertEquals(0L, step.getExecutionContext().getLong("counts.FETCHED"));
        for (ImportOutcome outcome : ImportOutcome.values()) {
            assertEquals(0L, step.getExecutionContext().getLong("counts." + outcome.name()));
        }
        verifyNoInteractions(persistence);
        verify(client).fetchPage(CrmSource.SALESFORCE, null);
        verifyNoMoreInteractions(client);
    }

    @Test
    void fetchesNextPageDuringCurrentPersistenceWithoutReadingFurtherAhead() throws Exception {
        CountDownLatch firstWrite = new CountDownLatch(1);
        CountDownLatch secondFetched = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondWrite = new CountDownLatch(1);
        CountDownLatch thirdFetched = new CountDownLatch(1);
        CountDownLatch releaseSecond = new CountDownLatch(1);
        when(client.fetchPage(CrmSource.SALESFORCE, null)).thenReturn(page("page-2", "one"));
        when(client.fetchPage(CrmSource.SALESFORCE, "page-2")).thenAnswer(invocation -> {
            assertTrue(firstWrite.await(5, SECONDS), "Page one persistence never started");
            secondFetched.countDown();
            return page("page-3", "two");
        });
        when(client.fetchPage(CrmSource.SALESFORCE, "page-3")).thenAnswer(invocation -> {
            assertTrue(secondWrite.await(5, SECONDS), "Page two persistence never started");
            thirdFetched.countDown();
            return page(null, "three");
        });
        when(persistence.importContact(same(connection), eq(contact("one")), anySet(), eq(importId))).thenAnswer(invocation -> {
            firstWrite.countDown();
            assertTrue(releaseFirst.await(5, SECONDS), "Page one persistence was not released");
            return ImportOutcome.IMPORTED;
        });
        when(persistence.importContact(same(connection), eq(contact("two")), anySet(), eq(importId))).thenAnswer(invocation -> {
            secondWrite.countDown();
            assertTrue(releaseSecond.await(5, SECONDS), "Page two persistence was not released");
            return ImportOutcome.IMPORTED;
        });
        when(persistence.importContact(same(connection), eq(contact("three")), anySet(), eq(importId))).thenReturn(ImportOutcome.IMPORTED);

        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<RepeatStatus> result = caller.submit(this::executeThreePages);
            assertTrue(secondFetched.await(5, SECONDS), "Page two was not fetched during page one persistence");
            verify(client, never()).fetchPage(CrmSource.SALESFORCE, "page-3");
            verify(persistence, never()).importContact(same(connection), eq(contact("two")), anySet(), eq(importId));

            releaseFirst.countDown();
            assertTrue(thirdFetched.await(5, SECONDS), "Page three was not fetched during page two persistence");
            verify(persistence, never()).importContact(same(connection), eq(contact("three")), anySet(), eq(importId));

            releaseSecond.countDown();
            assertEquals(RepeatStatus.FINISHED, result.get(5, SECONDS));
            assertEquals(3L, step.getExecutionContext().getLong("counts.IMPORTED"));
            InOrder writes = inOrder(persistence);
            writes.verify(persistence).importContact(same(connection), eq(contact("one")), anySet(), eq(importId));
            writes.verify(persistence).importContact(same(connection), eq(contact("two")), anySet(), eq(importId));
            writes.verify(persistence).importContact(same(connection), eq(contact("three")), anySet(), eq(importId));
        } finally {
            releaseFirst.countDown();
            releaseSecond.countDown();
            caller.shutdownNow();
            assertTrue(caller.awaitTermination(5, SECONDS), "Tasklet caller did not stop");
        }
    }

    @Test
    void subsequentRetrievalFailureEscapesInsteadOfReturningFinished() throws Exception {
        ImportRequestFailedException cause = new ImportRequestFailedException("Page two unavailable");
        when(client.fetchPage(CrmSource.SALESFORCE, null)).thenReturn(page("page-2", "one"));
        when(client.fetchPage(CrmSource.SALESFORCE, "page-2")).thenThrow(cause);
        when(persistence.importContact(same(connection), eq(contact("one")), anySet(), eq(importId))).thenReturn(ImportOutcome.IMPORTED);

        assertEquals(RepeatStatus.CONTINUABLE, executePage());
        ExecutionException failure = assertThrows(ExecutionException.class, this::executePage);

        assertSame(cause, failure.getCause());
        verify(persistence).importContact(same(connection), eq(contact("one")), anySet(), eq(importId));
        verifyNoMoreInteractions(persistence);
    }

    @Test
    void unexpectedDatabaseFailureStopsBeforeProcessingRemainingContacts() {
        when(client.fetchPage(CrmSource.SALESFORCE, null)).thenReturn(page(null, "one", "two"));
        DataAccessResourceFailureException cause = new DataAccessResourceFailureException("Database unavailable");
        when(persistence.importContact(same(connection), eq(contact("one")), anySet(), eq(importId))).thenThrow(cause);

        assertSame(cause, assertThrows(DataAccessResourceFailureException.class, this::executePage));

        verify(persistence, never()).importContact(same(connection), eq(contact("two")), anySet(), eq(importId));
    }

    private RepeatStatus executeThreePages() throws Exception {
        assertEquals(RepeatStatus.CONTINUABLE, executePage());
        assertEquals(RepeatStatus.CONTINUABLE, executePage());
        return executePage();
    }

    private RepeatStatus executePage() throws Exception {
        return tasklet.execute(new StepContribution(step), chunkContext);
    }
}
