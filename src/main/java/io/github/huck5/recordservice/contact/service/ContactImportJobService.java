package io.github.huck5.recordservice.contact.service;

import io.github.huck5.recordservice.CrmSource;
import io.github.huck5.recordservice.contact.dto.ContactImportResponse;
import io.github.huck5.recordservice.contact.entity.CrmConnection;
import io.github.huck5.recordservice.contact.exception.CrmConnectionNotFundException;
import io.github.huck5.recordservice.contact.exception.ImportJobFailedException;
import io.github.huck5.recordservice.contact.repository.CrmConnectionRepository;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.InvalidJobParametersException;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.launch.JobRestartException;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class ContactImportJobService {
    public static final String CONNECTION_ID = "connectionId";
    public static final String IMPORT_ID = "importId";
    public static final String CRM_SOURCE = "crmSource";

    private final CrmConnectionRepository crmConnectionRepository;
    private final JobOperator jobOperator;
    private final JobRepository jobRepository;
    private final Job contactImportJob;

    public ContactImportJobService(CrmConnectionRepository crmConnectionRepository,
                                   JobOperator jobOperator,
                                   JobRepository jobRepository,
                                   @Qualifier("contactImportJob") Job contactImportJob) {
        this.crmConnectionRepository = crmConnectionRepository;
        this.jobOperator = jobOperator;
        this.jobRepository = jobRepository;
        this.contactImportJob = contactImportJob;
    }

    public ContactImportResponse importContacts(long executionId) throws JobRestartException {

        JobExecution prevExecution = Optional.ofNullable(jobRepository.getJobExecution(executionId))
                .filter(execution -> contactImportJob.getName().equals(execution.getJobInstance().getJobName()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Import execution %d not found".formatted(executionId)));
        String sourceName = Optional.ofNullable(prevExecution.getJobParameters().getString(CRM_SOURCE))
                .orElseThrow(() -> new IllegalStateException(
                        "Import execution %d has no CRM source".formatted(executionId)));
        CrmSource crmSource = CrmSource.valueOf(sourceName);

        JobExecution execution = jobOperator.restart(prevExecution);

        return getContactImportResponse(crmSource, execution);
    }

    public ContactImportResponse importContacts(CrmSource crmSource) throws JobInstanceAlreadyCompleteException, InvalidJobParametersException, JobExecutionAlreadyRunningException, JobRestartException {
        CrmConnection crmConnection = crmConnectionRepository.findByCrmSource(crmSource).orElseThrow(
                () -> new CrmConnectionNotFundException(
                        "CrmConnection not found for source: %s".formatted(crmSource.name())));

        JobParameters parameters = new JobParametersBuilder().addLong(CONNECTION_ID, crmConnection.getId())
                .addString(IMPORT_ID, UUID.randomUUID().toString()).addString(CRM_SOURCE, crmSource.name())
                .toJobParameters();

        JobExecution execution = jobOperator.start(contactImportJob, parameters);

        return getContactImportResponse(crmSource, execution);
    }

    private static ContactImportResponse getContactImportResponse(CrmSource crmSource, JobExecution execution) {
        if (execution.getStatus() != BatchStatus.COMPLETED) {
            List<Throwable> failures = execution.getAllFailureExceptions();

            Throwable cause = failures.isEmpty() ? null : failures.getFirst();

            ImportJobFailedException exception = new ImportJobFailedException(
                    "Import did not complete: " + execution.getStatus(), cause);
            failures.stream().skip(1).forEach(exception::addSuppressed);

            throw exception;
        }

        StepExecution step = execution.getStepExecutions().stream()
                .filter(s -> "contactImportStep".equals(s.getStepName())).findFirst()
                .orElseThrow(() -> new IllegalStateException("Import step execution missing"));

        ExecutionContext context = step.getExecutionContext();

        return ContactImportResponse.builder().source(crmSource).fetched(context.getLong("counts.FETCHED"))
                .imported(context.getLong("counts.IMPORTED")).skipped(context.getLong("counts.SKIPPED"))
                .invalidExternalId(context.getLong("counts.INVALID_EXTERNAL_ID"))
                .invalidContact(context.getLong("counts.INVALID_CONTACT")).failed(context.getLong("counts.FAILED"))
                .build();
    }

}
