package com.stripe.inbox.scheduler;

import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.stripe.inbox.worker.CheckoutEventProcessingService;
import com.stripe.inbox.worker.ProcessingFailure;
import com.stripe.inbox.worker.FailureCode;

import javax.sql.DataSource;
import java.util.UUID;

/**
 * Task definitions and scheduler client wiring for Stripe Inbox.
 *
 * <p>The task instance ID is the inbox event UUID (string form). db-scheduler
 * uses the tuple (task_name, task_instance) as the primary key in scheduled_tasks,
 * which enforces one outstanding task per inbox event at the database level.
 *
 * <p>Phase 3: The task handler delegates to {@link CheckoutEventProcessingService},
 * which implements the three-transaction protocol (TX2 claim, Stripe API call outside
 * any transaction, TX3 fulfillment).
 *
 * <p>The task name {@value #PROCESS_EVENT_TASK_NAME} is permanently fixed. Changing it
 * would leave orphan rows in scheduled_tasks for any events ingested before the rename.
 */
public final class StripeInboxTaskDefinitions {

    public static final String PROCESS_EVENT_TASK_NAME = "stripe-inbox-process-event";

    /**
     * Reusable OneTimeTask descriptor used by SchedulerClient for enqueueing tasks.
     * The actual execution handler is bound when building the worker Scheduler.
     */
    public static final OneTimeTask<Void> PROCESS_EVENT_TASK = Tasks.oneTime(PROCESS_EVENT_TASK_NAME)
        .execute((taskInstance, executionContext) -> {
            throw new UnsupportedOperationException(
                "Phase 2 staging safety: Worker execution not yet activated until Phase 3.");
        });

    /**
     * Creates the task definition wired to a real handler.
     *
     * @param processingService The processing service to delegate to
     * @return OneTimeTask configured with the real execution handler
     */
    public static OneTimeTask<Void> buildProcessEventTask(CheckoutEventProcessingService processingService,
            StripeInboxFailureHandler failureHandler) {
        return Tasks.oneTime(PROCESS_EVENT_TASK_NAME)
            .onFailure(failureHandler)
            .onDeadExecution(failureHandler)
            .execute((taskInstance, executionContext) -> {
                UUID inboxEventId;
                try {
                    inboxEventId = UUID.fromString(taskInstance.getId());
                    if (!inboxEventId.toString().equals(taskInstance.getId())) throw new IllegalArgumentException();
                } catch (IllegalArgumentException invalid) {
                    throw new ProcessingFailure(FailureCode.MALFORMED_TASK);
                }
                processingService.process(inboxEventId);
            });
    }

    /**
     * Creates a {@link SchedulerClient} for enqueueing tasks from within
     * ingestion transactions (TX1). Does not start background polling.
     *
     * @param dataSource Must be a {@code TransactionAwareDataSourceProxy} to allow
     *                   the scheduled_tasks insert to participate in TX1.
     * @param task       The task definition (needed for SchedulerClient to know the task name and serializer)
     */
    public static SchedulerClient createSchedulerClient(DataSource dataSource, OneTimeTask<Void> task) {
        return SchedulerClient.Builder.create(dataSource, task).build();
    }

    public static SchedulerClient createSchedulerClient(DataSource dataSource) {
        return SchedulerClient.Builder.create(dataSource, PROCESS_EVENT_TASK).build();
    }

    private StripeInboxTaskDefinitions() {
    }
}
