package com.banking.util;

import org.slf4j.MDC;

/**
 * Utility to manage SLF4J MDC (Mapped Diagnostic Context) for structured logging.
 *
 * Usage:
 *   try (var ctx = LogContext.of(txnId, accountId, "WITHDRAWAL")) {
 *       // all logs within this block will carry transactionId, accountId, operation
 *   }
 */
public class LogContext implements AutoCloseable {

    public static final String KEY_TXN_ID     = "transactionId";
    public static final String KEY_ACCOUNT_ID = "accountId";
    public static final String KEY_OPERATION  = "operation";
    public static final String KEY_RESULT     = "result";
    public static final String KEY_DURATION   = "duration";
    public static final String KEY_ERROR_CAT  = "errorCategory";

    private LogContext() {}

    public static LogContext of(String transactionId, String accountId, String operation) {
        MDC.put(KEY_TXN_ID,     transactionId != null ? transactionId : "");
        MDC.put(KEY_ACCOUNT_ID, accountId     != null ? accountId     : "");
        MDC.put(KEY_OPERATION,  operation     != null ? operation      : "");
        return new LogContext();
    }

    public static void setResult(String result) {
        MDC.put(KEY_RESULT, result != null ? result : "");
    }

    public static void setDuration(long durationMs) {
        MDC.put(KEY_DURATION, String.valueOf(durationMs));
    }

    public static void setErrorCategory(String category) {
        MDC.put(KEY_ERROR_CAT, category != null ? category : "");
    }

    public static void clear() {
        MDC.remove(KEY_TXN_ID);
        MDC.remove(KEY_ACCOUNT_ID);
        MDC.remove(KEY_OPERATION);
        MDC.remove(KEY_RESULT);
        MDC.remove(KEY_DURATION);
        MDC.remove(KEY_ERROR_CAT);
    }

    @Override
    public void close() {
        clear();
    }
}
