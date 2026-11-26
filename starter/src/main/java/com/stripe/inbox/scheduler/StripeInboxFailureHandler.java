package com.stripe.inbox.scheduler;

import com.github.kagkarlsson.scheduler.task.DeadExecutionHandler;
import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.ExecutionOperations;
import com.github.kagkarlsson.scheduler.task.FailureHandler;
import com.stripe.inbox.domain.InboxProcessingState;
import com.stripe.inbox.repository.StripeInboxRepository;
import com.stripe.inbox.worker.CheckoutRetryPolicy;
import com.stripe.inbox.worker.FailureCode;
import com.stripe.inbox.worker.ProcessingFailure;
import org.apache.commons.codec.digest.DigestUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/** Applies durable inbox decisions through the scheduler's captured execution version. */
public final class StripeInboxFailureHandler implements FailureHandler<Void>, DeadExecutionHandler<Void> {
    private static final Logger log = LoggerFactory.getLogger(StripeInboxFailureHandler.class);
    private final StripeInboxRepository repository;
    private final JdbcTemplate jdbc;
    private final CheckoutRetryPolicy policy;
    private final TransactionTemplate transaction;

    public StripeInboxFailureHandler(StripeInboxRepository repository, CheckoutRetryPolicy policy,
            PlatformTransactionManager manager, JdbcTemplate jdbc) {
        this.repository = repository;
        this.jdbc = jdbc;
        this.policy = policy;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(10);
    }

    @Override
    public void onFailure(ExecutionComplete completed, ExecutionOperations<Void> operations) {
        apply(completed, operations, false);
    }

    @Override
    public void deadExecution(ExecutionComplete completed, ExecutionOperations<Void> operations) {
        apply(completed, operations, true);
    }

    private void apply(ExecutionComplete completed, ExecutionOperations<Void> operations, boolean recovery) {
        try {
            Execution execution = completed.getExecution();
            String instanceId = execution.getId();
            UUID inboxId;
            try {
                inboxId = UUID.fromString(instanceId);
                if (!inboxId.toString().equals(instanceId)) throw new IllegalArgumentException();
            } catch (IllegalArgumentException malformed) {
                retainInvalid(completed, operations, instanceId, FailureCode.MALFORMED_TASK);
                return;
            }
            InboxProcessingState state = recovery ? transaction.execute(tx -> {
                var current = repository.lockProcessingState(inboxId).orElse(null);
                if (current == null || current.terminal() || current.nextAttemptAt() != null) return current;
                requireCurrentPick(execution);
                if (!repository.deferRecovery(inboxId, current.generation(), policy.delay(Math.max(1, current.attempts())))) {
                    throw new ProcessingFailure(FailureCode.SCHEDULER_WRITE_FAILED);
                }
                return repository.findProcessingState(inboxId).orElseThrow();
            }) : repository.findProcessingState(inboxId).orElse(null);
            if (state == null) {
                retainInvalid(completed, operations, instanceId, FailureCode.MISSING_INBOX);
            } else if (state.terminal()) {
                operations.remove();
            } else {
                int failures = (int) Math.min(1000L, (long) completed.getExecution().consecutiveFailures + 1);
                var due = state.nextAttemptAt() != null ? state.nextAttemptAt()
                    : state.databaseNow().plus(policy.delay(failures));
                operations.reschedule(completed, due);
            }
        } catch (ProcessingFailure safe) {
            throw safe;
        } catch (RuntimeException unsafe) {
            // Callback errors are also logged by db-scheduler; retain the task without a raw cause chain.
            throw new ProcessingFailure(FailureCode.SCHEDULER_WRITE_FAILED);
        }
    }

    private void requireCurrentPick(Execution execution) {
        // Keep the captured pick stable through the due commit. ExecutionOperations
        // runs after this transaction releases both row locks.
        boolean current = !jdbc.query("""
            SELECT 1 FROM scheduled_tasks
            WHERE task_name = ? AND task_instance = ? AND version = ? AND picked
            FOR SHARE
            """, (rs, row) -> rs.getInt(1), execution.getTaskName(), execution.getId(), execution.version).isEmpty();
        if (!current) throw new ProcessingFailure(FailureCode.STALE_LEASE);
    }

    private void retainInvalid(ExecutionComplete completed, ExecutionOperations<Void> operations,
            String instanceId, FailureCode code) {
        log.error("Retained inbox task fingerprint={} code={}", DigestUtils.sha256Hex(instanceId), code.name());
        operations.reschedule(completed, completed.getTimeDone().plus(policy.maxDelay()));
    }
}
