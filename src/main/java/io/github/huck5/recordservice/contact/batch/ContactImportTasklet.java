package io.github.huck5.recordservice.contact.batch;

import io.github.huck5.recordservice.CrmSource;
import io.github.huck5.recordservice.contact.client.ContactImportClient;
import io.github.huck5.recordservice.contact.dto.ContactRetrievalResponse;
import io.github.huck5.recordservice.contact.dto.CrmContactDto;
import io.github.huck5.recordservice.contact.entity.CrmConnection;
import io.github.huck5.recordservice.contact.exception.CrmConnectionNotFundException;
import io.github.huck5.recordservice.contact.exception.ImportRequestFailedException;
import io.github.huck5.recordservice.contact.repository.CrmConnectionRepository;
import io.github.huck5.recordservice.contact.service.ContactImportJobService;
import io.github.huck5.recordservice.contact.service.ContactImportPersistenceService;
import io.github.huck5.recordservice.contact.service.ImportOutcome;
import org.jspecify.annotations.NonNull;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;

import static io.github.huck5.recordservice.contact.service.ContactImportJobService.CRM_SOURCE;

@Component
@StepScope
public class ContactImportTasklet implements Tasklet {
    public static final String PREFETCHED_PAGE = "prefetchedPage";
    public static final String COUNTS_FETCHED = "counts.FETCHED";
    public static final String IMPORT_NEXT_TOKEN = "import.nextToken";
    private final ContactImportClient importClient;
    private final Executor prefetchExecutor;
    private final ContactImportPersistenceService contactImportPersistenceService;
    private final CrmConnectionRepository crmConnectionRepository;
    private CompletableFuture<ContactRetrievalResponse> prefetchedPage;

    public ContactImportTasklet(ContactImportClient importClient,
                                @Qualifier("prefetchExecutor") Executor prefetchExecutor,
                                ContactImportPersistenceService contactImportPersistenceService,
                                CrmConnectionRepository crmConnectionRepository) {
        this.importClient = importClient;
        this.prefetchExecutor = prefetchExecutor;
        this.contactImportPersistenceService = contactImportPersistenceService;
        this.crmConnectionRepository = crmConnectionRepository;
    }

    @Override
    public RepeatStatus execute(StepContribution contribution,
                                @NonNull ChunkContext chunkContext) throws ExecutionException, InterruptedException {
        // Add totals to execution context
        ExecutionContext context = contribution.getStepExecution().getExecutionContext();
        Long connectionId = contribution.getStepExecution().getJobParameters()
                .getLong(ContactImportJobService.CONNECTION_ID);

        if (connectionId == null) {
            throw new IllegalArgumentException("CONNECTION_ID is required");
        }

        CrmConnection crmConnection = crmConnectionRepository.findById(connectionId).orElseThrow(
                () -> new CrmConnectionNotFundException("CrmConnection not found for id: " + connectionId));

        String source = contribution.getStepExecution().getJobParameters().getString(CRM_SOURCE);
        if (source == null) {
            throw new IllegalArgumentException("CRM_SOURCE is required");
        }

        CrmSource crmSource = CrmSource.valueOf(source);

        if (context.getLong("import.pagesComplete", 0L) == 1L) {
            return RepeatStatus.FINISHED;
        }

        String currentToken = context.get(IMPORT_NEXT_TOKEN, String.class);
        CompletableFuture<?> prefetchedPage = (CompletableFuture<?>) chunkContext.removeAttribute(PREFETCHED_PAGE);

        ContactRetrievalResponse page = prefetchedPage == null ? importClient.fetchPage(crmSource,
                currentToken) : (ContactRetrievalResponse) prefetchedPage.get();

        if (page.hasMore()) {
            queueNextPageFetch(chunkContext, page, crmSource);
        }

        String importId = contribution.getStepExecution().getJobParameters()
                .getString(ContactImportJobService.IMPORT_ID);

        @SuppressWarnings("unchecked")
        Set<Long> savedIds = (Set<Long>) context.get("import.creditedLinkIds");
        Set<Long> creditedLinkIds = new HashSet<>(savedIds == null ? Set.of() : savedIds);

        // Process the CURRENT page on the tasklet's thread
        Map<ImportOutcome, Long> pageCounts = persistPage(crmConnection, page, creditedLinkIds, importId);
        context.putLong(COUNTS_FETCHED, context.getLong(COUNTS_FETCHED, 0L) + page.contacts().size());

        // Save this alongside the page counts and cursor.
        context.put("import.creditedLinkIds", creditedLinkIds);

        for (ImportOutcome outcome : ImportOutcome.values()) {
            String key = "counts." + outcome.name();
            long pageCount = pageCounts.getOrDefault(outcome, 0L);
            context.putLong(key, context.getLong(key, 0L) + pageCount);
        }

        if (page.hasMore()) {
            // Update the continuation token and return
            context.putString(IMPORT_NEXT_TOKEN, page.continuationToken());
            return RepeatStatus.CONTINUABLE;
        }

        // Remove the import token, update the pagesCompleted - no further pages, so we are done.
        context.remove(IMPORT_NEXT_TOKEN);
        context.putLong("import.pagesComplete", 1L);
        return RepeatStatus.FINISHED;
    }

    private void queueNextPageFetch(@NonNull ChunkContext chunkContext,
                                    ContactRetrievalResponse page,
                                    CrmSource crmSource) {
        String nextToken = page.continuationToken();
        if (!StringUtils.hasText(nextToken)) {
            throw new ImportRequestFailedException("CRM returned hasMore=true without a continuation token.");
        }
        // Submit the next HTTP fetch to a worker thread
        CompletableFuture<ContactRetrievalResponse> nextPageFuture = CompletableFuture.supplyAsync(
                () -> importClient.fetchPage(crmSource, nextToken), prefetchExecutor);
        chunkContext.setAttribute(PREFETCHED_PAGE, nextPageFuture);
    }

    private Map<ImportOutcome, Long> persistPage(CrmConnection crmConnection,
                                                 ContactRetrievalResponse page,
                                                 Set<Long> creditedLinkIds,
                                                 String importId) {
        Map<ImportOutcome, Long> counts = new EnumMap<>(ImportOutcome.class);

        for (CrmContactDto contactDto : page.contacts()) {
            ImportOutcome outcome = contactImportPersistenceService.importContact(crmConnection, contactDto,
                    creditedLinkIds, importId);
            counts.merge(outcome, 1L, Long::sum);
        }

        return counts;
    }
}
