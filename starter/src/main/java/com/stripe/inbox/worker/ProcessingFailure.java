package com.stripe.inbox.worker;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import java.sql.SQLException;

/** Safe application-to-scheduler signal. No caller text, causes or suppressed exceptions. */
public class ProcessingFailure extends RuntimeException {
    private final FailureCode code;

    public ProcessingFailure(FailureCode code) {
        super(code.name(), null, false, false);
        this.code = code;
    }

    public FailureCode code() { return code; }

    public static FailureCode classify(RuntimeException failure) {
        if (failure instanceof ProcessingFailure safe) return safe.code();
        if (failure instanceof StaleLeaseException) return FailureCode.STALE_LEASE;
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return FailureCode.WORKER_INTERRUPTED;
            }
            if (cause instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && (state.startsWith("08") || state.equals("40001")
                        || state.equals("40P01") || state.equals("55P03") || state.equals("57014"))) {
                    return FailureCode.DB_TRANSIENT;
                }
            }
        }
        if (failure instanceof TransientDataAccessException || failure instanceof RecoverableDataAccessException
                || failure instanceof DataAccessResourceFailureException) return FailureCode.DB_TRANSIENT;
        return FailureCode.UNEXPECTED_FAILURE;
    }
}
