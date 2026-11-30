package com.banking.util;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Utility to generate unique transaction IDs.
 */
public final class TransactionIdGenerator {

    private static final AtomicLong counter = new AtomicLong(100000L);

    private TransactionIdGenerator() {}

    /**
     * Generates a sequential transaction ID like TXN100001.
     */
    public static String nextId() {
        return "TXN" + counter.getAndIncrement();
    }

    /**
     * Generates a UUID-based transaction ID for external callers.
     */
    public static String nextUuidId() {
        return "TXN-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
    }
}
